package io.paymentledger;

import java.time.OffsetDateTime;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import io.paymentledger.sweeper.Sweeper;
import io.paymentledger.webhook.InboxWorker;

/** Runs the background jobs. Tests switch this off and call the jobs themselves. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.workers-enabled", havingValue = "true", matchIfMissing = true)
class Workers {
    private final InboxWorker inbox;
    private final Sweeper sweeper;

    Workers(InboxWorker inbox, Sweeper sweeper) {
        this.inbox = inbox;
        this.sweeper = sweeper;
    }

    @Scheduled(fixedDelayString = "PT0.5S")
    void processWebhooks() {
        inbox.drain();
    }

    @Scheduled(fixedDelayString = "PT10S")
    void checkPendingPayments() {
        sweeper.sweep(OffsetDateTime.now());
        sweeper.sweepRefunds(OffsetDateTime.now());
    }
}
