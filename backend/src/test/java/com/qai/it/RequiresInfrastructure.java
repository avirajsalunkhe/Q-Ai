package com.qai.it;

import java.io.IOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.net.InetSocketAddress;
import java.net.Socket;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Skips (never fakes) integration tests when the real MySQL/Redis are not reachable or their credentials are not in
 * the environment. Evaluated before the Spring context is created. Start them with scripts/start.ps1 -InfraOnly.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(RequiresInfrastructure.Condition.class)
public @interface RequiresInfrastructure {
    final class Condition implements ExecutionCondition {

        @Override
        public ConditionEvaluationResult evaluateExecutionCondition(
            ExtensionContext context
        ) {
            if (ItEnv.get("QAI_DB_PASSWORD", null) == null) {
                return ConditionEvaluationResult.disabled(
                    "QAI_DB_PASSWORD not set; integration tests skipped"
                );
            }
            for (String[] target : new String[][] {
                { "MySQL", ItEnv.dbHost(), String.valueOf(ItEnv.dbPort()) },
                {
                    "Redis",
                    ItEnv.redisHost(),
                    String.valueOf(ItEnv.redisPort()),
                },
            }) {
                if (!reachable(target[1], Integer.parseInt(target[2]))) {
                    return ConditionEvaluationResult.disabled(
                        target[0] +
                            " not reachable at " +
                            target[1] +
                            ":" +
                            target[2] +
                            "; integration tests skipped"
                    );
                }
            }
            return ConditionEvaluationResult.enabled(
                "MySQL and Redis reachable"
            );
        }

        private static boolean reachable(String host, int port) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 1_000);
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }
}
