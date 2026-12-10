package com.qai.authentication.internal;

import com.qai.authentication.AuthProperties;
import com.qai.authorization.DefaultRoles;
import com.qai.authorization.RoleService;
import com.qai.users.UserService;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates the first SUPER_ADMIN from QAI_BOOTSTRAP_ADMIN_EMAIL / QAI_BOOTSTRAP_ADMIN_PASSWORD when that user does
 * not exist yet. Idempotent; an existing account is never modified (its password is not reset). Runs after the
 * RBAC catalog is seeded.
 */
@Component
@Order(20)
public class BootstrapAdministrator implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(
        BootstrapAdministrator.class
    );

    private final AuthProperties properties;
    private final UserService users;
    private final RoleService roles;
    private final TransactionTemplate tx;

    public BootstrapAdministrator(
        AuthProperties properties,
        UserService users,
        RoleService roles,
        TransactionTemplate tx
    ) {
        this.properties = properties;
        this.users = users;
        this.roles = roles;
        this.tx = tx;
    }

    @Override
    public void run(ApplicationArguments args) {
        AuthProperties.Bootstrap bootstrap = properties.bootstrap();
        if (!bootstrap.configured()) {
            log.info(
                "No bootstrap administrator configured (QAI_BOOTSTRAP_ADMIN_EMAIL unset)"
            );
            return;
        }
        tx.executeWithoutResult(s -> {
            if (users.findByEmail(bootstrap.email()).isPresent()) {
                return;
            }
            String name =
                bootstrap.displayName() == null ||
                bootstrap.displayName().isBlank()
                    ? "Administrator"
                    : bootstrap.displayName();
            UUID id = users.ensureActiveUser(
                bootstrap.email(),
                name,
                bootstrap.password()
            );
            Set<String> current = new HashSet<>(roles.globalRolesOf(id));
            current.add(DefaultRoles.SUPER_ADMIN);
            roles.setGlobalRoles(id, current, id);
            log.info("Bootstrap administrator created: userId={}", id);
        });
    }
}
