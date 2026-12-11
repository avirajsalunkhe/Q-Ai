package com.qai.notifications.internal;

import com.qai.notifications.MailService;
import com.qai.users.PasswordResetDelivery;
import org.springframework.stereotype.Component;

/** Self-service password-reset links by e-mail, when SMTP is configured. */
@Component
public class PasswordResetMail implements PasswordResetDelivery {

    private final MailService mail;

    public PasswordResetMail(MailService mail) {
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
            "Reset your Q-AI password",
            "A password reset was requested for your Q-AI account.\n\nOpen this link to choose a new password. It works " +
            "once and expires soon:\n\n" + link + "\n\nIf you did not ask for this, ignore this e-mail; your password " +
            "stays unchanged.\n"
        );
    }
}
