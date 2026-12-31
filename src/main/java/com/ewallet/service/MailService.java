package com.ewallet.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskExecutor;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Sends email in the background, after the changes are saved. */
@Slf4j(topic = "MailService")
@Service
public class MailService {

    private final JavaMailSenderImpl sender;
    private final TaskExecutor executor;
    private final boolean enabled;
    private final String from;

    public MailService(JavaMailSenderImpl sender,
                       @Qualifier("applicationTaskExecutor") TaskExecutor executor,
                       @Value("${app.mail.enabled:false}") boolean enabled,
                       @Value("${app.mail.from:no-reply@ewallet.local}") String from) {
        this.sender = sender;
        this.executor = executor;
        this.enabled = enabled;
        this.from = from;
    }

    /** Whether email is set up. */
    public boolean isEnabled() {
        return enabled;
    }

    /** Sends once the current transaction is saved, or straight away without one. */
    public void sendAfterCommit(String to, String subject, String body) {
        if (!enabled) {
            // Don't log the body, it has the reset code in it.
            log.info("Mail is off, so nothing was sent for subject='{}'", subject);
            return;
        }
        Runnable delivery = () -> executor.execute(() -> deliver(to, subject, body));
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            delivery.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                delivery.run();
            }
        });
    }

    private void deliver(String to, String subject, String body) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom("E-Wallet <" + from + ">");
        message.setTo(to);
        message.setSubject(subject);
        message.setText(body);
        try {
            sender.send(message);
            log.info("Sent email with subject='{}'", subject);
        } catch (RuntimeException e) {
            log.error("Could not send email with subject='{}': {}", subject, e.getMessage());
        }
    }

    /** Logs at startup if the mail login works. */
    @EventListener(ApplicationReadyEvent.class)
    public void checkSettings() {
        if (!enabled) {
            log.info("Mail is off. Password reset by email won't work.");
            return;
        }
        executor.execute(() -> {
            try {
                sender.testConnection();
                log.info("Mail is ready, using {}", sender.getHost());
            } catch (Exception e) {
                log.error("Mail settings don't work, so no email will arrive: {}", e.getMessage());
            }
        });
    }
}
