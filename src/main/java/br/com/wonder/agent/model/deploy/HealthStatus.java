package br.com.wonder.agent.model.deploy;

import java.time.Instant;

/**
 * @param pending verificação não concluída porque o runtime está parado ou subindo — não é falha da
 *                aplicação; {@code healthy} continua {@code false} (o central não distingue)
 */
public record HealthStatus(
    boolean healthy,
    String details,
    Instant checkedAt,
    boolean pending
) {
    public HealthStatus(boolean healthy, String details, Instant checkedAt) {
        this(healthy, details, checkedAt, false);
    }

    public static HealthStatus ok() {
        return new HealthStatus(true, null, Instant.now());
    }

    public static HealthStatus unhealthy(String reason) {
        return new HealthStatus(false, reason, Instant.now());
    }

    public static HealthStatus pending(String reason) {
        return new HealthStatus(false, reason, Instant.now(), true);
    }
}
