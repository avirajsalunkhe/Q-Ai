package com.qai.testrepository.internal;

import com.qai.testrepository.PublicationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Finishes or aborts repository publications a crash left PREPARED (see PublicationService). */
@Component
public class PublicationRecovery {

    private static final Logger log = LoggerFactory.getLogger(PublicationRecovery.class);

    private final PublicationService publications;

    public PublicationRecovery(PublicationService publications) {
        this.publications = publications;
    }

    @Scheduled(
        fixedDelayString = "${qai.repository.recovery-interval:PT1M}",
        initialDelayString = "${qai.repository.recovery-initial-delay:PT30S}"
    )
    public void run() {
        try {
            int recovered = publications.recoverStale();
            if (recovered > 0) log.warn("Repository recovery handled {} interrupted publications", recovered);
        } catch (RuntimeException e) {
            log.error("Repository recovery failed; will retry next cycle", e);
        }
    }
}
