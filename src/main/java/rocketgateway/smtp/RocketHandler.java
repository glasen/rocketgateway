package rocketgateway.smtp;

import org.subethamail.smtp.MessageHandler;
import org.subethamail.smtp.RejectException;
import rocketgateway.message.RocketEmlAddress;
import rocketgateway.message.RocketEmlAttachment;
import rocketgateway.message.RocketEmlMessage;
import rocketgateway.rocketchat.Helpers;
import rocketgateway.rocketchat.RocketChatAPI;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class RocketHandler implements MessageHandler {
    private final RocketChatAPI bot;
    private final boolean getSpam;
    private final String spamChannel;
    private final Set<String> envelopeRecipients = new LinkedHashSet<>();

    public RocketHandler(RocketChatAPI bot, boolean getSpam, String spamChannel) {
        this.bot = bot;
        this.getSpam = getSpam;
        this.spamChannel = spamChannel;
    }

    @Override
    public void from(String from) {
    }

    @Override
    public void recipient(String recipient) {
        /* The envelope recipients (RCPT TO) are the only place where Bcc recipients show up, because the
           sender removes the Bcc header before the mail is sent.
         */
        String address = Helpers.safeString(recipient).strip();

        if (address.startsWith("<") && address.endsWith(">")) {
            address = address.substring(1, address.length() - 1).strip();
        }

        if (!address.isEmpty()) {
            this.envelopeRecipients.add(address);
        }
    }

    @Override
    public String data(InputStream data) throws RejectException, IOException {
        /* SubEthaSMTP only advertises the maximum size, it doesn't enforce it while the data is received.
           Read at most one byte more than allowed so a huge mail can never fill the heap.
        */
        byte[] raw = data.readNBytes(RocketSMTPServer.MAX_MESSAGE_SIZE + 1);

        if (raw.length > RocketSMTPServer.MAX_MESSAGE_SIZE) {
            // Discard the rest, so the client receives the 552 reply instead of a reset connection.
            data.transferTo(OutputStream.nullOutputStream());
            throw new RejectException(552, "Message exceeds the maximum size");
        }

        RocketEmlMessage rocketMessage = new RocketEmlMessage(new ByteArrayInputStream(raw));
        rocketMessage.parseEML();
        String message = rocketMessage.makeMessage();
        String alias = Helpers.escapeMentions(rocketMessage.getSender());

        // Header recipients (To, Cc, Bcc) and envelope recipients, each address only once.
        Set<String> addresses = new LinkedHashSet<>();
        for (RocketEmlAddress recipient : rocketMessage.getRecipients()) {
            addresses.add(recipient.address().strip().toLowerCase(Locale.ROOT));
        }
        for (String recipient : this.envelopeRecipients) {
            addresses.add(recipient.toLowerCase(Locale.ROOT));
        }

        // Several addresses can map to the same channel or user. Every target gets the mail only once.
        Set<String> targets = new LinkedHashSet<>();
        boolean unknownRecipient = false;

        for (String address : addresses) {
            String target = this.bot.resolveEmailAddress(address);

            if (target == null) {
                unknownRecipient = true;
            } else {
                targets.add(target);
            }
        }

        // Mails to unknown addresses are posted to the spam channel once, no matter how many there are.
        if (unknownRecipient && this.getSpam) {
            String spamTarget = RocketChatAPI.channelTarget(this.spamChannel);

            if (spamTarget != null) {
                targets.add(spamTarget);
            }
        }

        for (String target : targets) {
            deliver(rocketMessage, message, target, alias);
        }

        return "OK";
    }

    /**
     * Posts the message and its attachments to one target. Notes about failed or skipped attachments are
     * posted to the same target.
     */
    private void deliver(RocketEmlMessage rocketMessage, String message, String target, String alias) {
        // The room-id is returned per message, so concurrent mails can never mix up their rooms.
        String roomId = this.bot.sendMessageToTarget(message, target, alias);

        if (roomId == null) {
            return;
        }

        List<RocketEmlAttachment> attachments = rocketMessage.getAttachments();
        boolean uploadFailed = false;

        for (RocketEmlAttachment attachment : attachments) {
            try {
                String boundary = RocketEmlAttachment.newBoundary();
                byte[] attachmentData = attachment.getUploadData(boundary);
                this.bot.uploadFileToRoom(attachmentData, boundary, roomId);
            } catch (IOException | RuntimeException e) {
                uploadFailed = true;
            }
        }

        if (uploadFailed) {
            this.bot.sendMessageToTarget("_Couldn't upload attachments!_", target, null);
        }

        if (rocketMessage.getSkippedAttachments() > 0) {
            this.bot.sendMessageToTarget(String.format("_%d attachment(s) skipped (too many or too large)._",
                    rocketMessage.getSkippedAttachments()), target, null);
        }
    }

    @Override
    public void done() {
    }
}
