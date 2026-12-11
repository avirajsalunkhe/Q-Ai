package com.qai.users;

/**
 * Optionally e-mails the activation link of a newly created user (in addition to showing it once to the
 * administrator). Implemented by the notifications module when e-mail is configured.
 */
public interface ActivationLinkDelivery {
    boolean available();

    /** Called inside the creating transaction; implementations send only after it commits. */
    void deliver(String email, String link);
}
