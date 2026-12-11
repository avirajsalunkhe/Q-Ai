package com.qai.notifications.internal;

import com.qai.notifications.MailService;
import com.qai.users.ActivationLinkDelivery;
import org.springframework.stereotype.Component;

/** Activation links of new users by e-mail, when SMTP is configured (the administrator still sees the link once). */
@Component
public class ActivationMail implements ActivationLinkDelivery {

    private final MailService mail;

    public ActivationMail(MailService mail) {
        this.mail = mail;
    }

    @Override
    public boolean available() {
        return mail.available();
    }

    @Override
    public void deliver(String email, String link) {
        mail.sendAfterCommit(
            email,
            "Activate your Q-AI account",
            "An administrator created a Q-AI account for you.\n\nOpen this link to set your password. It works once " +
            "and expires:\n\n" + link + "\n"
        );
    }
}
