package com.qai.authorization.internal;

import com.qai.authorization.DefaultRoles;
import com.qai.authorization.DefaultRoles.RoleDefinition;
import com.qai.authorization.domain.RbacRepository;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Idempotently seeds the permission catalog and the built-in roles at startup. A built-in role's permissions are
 * written only when the role is created, so administrator changes survive restarts; SUPER_ADMIN is re-synced to
 * all permissions every time (new permissions in later releases).
 */
@Component
@Order(10)
public class RbacSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RbacSeeder.class);

    private final RbacRepository rbac;
    private final TransactionTemplate tx;
    private final Clock clock;

    public RbacSeeder(
        RbacRepository rbac,
        TransactionTemplate tx,
        Clock clock
    ) {
        this.rbac = rbac;
        this.tx = tx;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        tx.executeWithoutResult(status -> seed());
    }

    void seed() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        for (Permission p : Permission.values()) {
            rbac.upsertPermission(Ids.newId(), p.code(), p.description(), now);
        }
        int created = 0;
        for (RoleDefinition def : DefaultRoles.ALL) {
            var existing = rbac.findRole(def.code());
            if (existing.isEmpty()) {
                var id = Ids.newId();
                rbac.insertRole(
                    id,
                    def.code(),
                    def.name(),
                    def.description(),
                    def.scope(),
                    true,
                    now
                );
                rbac.replaceRolePermissions(
                    id,
                    def.permissions().stream().map(Permission::code).toList(),
                    now
                );
                created++;
            } else if (DefaultRoles.SUPER_ADMIN.equals(def.code())) {
                rbac.replaceRolePermissions(
                    existing.get().id(),
                    Arrays.stream(Permission.values())
                        .map(Permission::code)
                        .toList(),
                    now
                );
            }
        }
        log.info(
            "RBAC catalog ready: {} permissions, {} built-in roles created",
            Permission.values().length,
            created
        );
    }
}
