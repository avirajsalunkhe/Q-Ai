package com.qai.users.domain;

/** PENDING until the user sets a password through an activation link. DISABLED users cannot sign in. */
public enum UserStatus {
    PENDING,
    ACTIVE,
    DISABLED,
    LOCKED,
}
