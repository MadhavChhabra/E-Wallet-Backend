package com.ewallet.service;

import com.ewallet.model.PasswordResetToken;
import com.ewallet.model.User;
import com.ewallet.repository.PasswordResetTokenRepository;
import com.ewallet.repository.RefreshTokenRepository;
import com.ewallet.repository.UserRepository;
import com.ewallet.security.UserDetailsCacheEvictor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * Resets a password with a code sent by email. Only a hash of the code is saved,
 * it expires, and it stops working after too many wrong tries.
 */
@Slf4j(topic = "PasswordResetService")
@Service
public class PasswordResetService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserRepository userRepository;
    private final PasswordResetTokenRepository tokenRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final MailService mailService;
    private final UserDetailsCacheEvictor userDetailsCacheEvictor;

    @Value("${app.password-reset.otp-length:6}")
    private int otpLength;

    @Value("${app.password-reset.otp-expiry-minutes:10}")
    private long otpExpiryMinutes;

    @Value("${app.password-reset.max-attempts:5}")
    private int maxAttempts;

    @Value("${app.password-reset.expose-otp:false}")
    private boolean exposeOtp;

    public PasswordResetService(UserRepository userRepository,
                                PasswordResetTokenRepository tokenRepository,
                                RefreshTokenRepository refreshTokenRepository,
                                PasswordEncoder passwordEncoder,
                                MailService mailService,
                                UserDetailsCacheEvictor userDetailsCacheEvictor) {
        this.userRepository = userRepository;
        this.tokenRepository = tokenRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.userDetailsCacheEvictor = userDetailsCacheEvictor;
        this.mailService = mailService;
    }

    /** Creates a code and emails it. Returns the code only when expose-otp is on (for testing). */
    @Transactional
    public String requestReset(String email) {
        if (!mailService.isEnabled() && !exposeOtp) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "We can't send reset codes at the moment. Please try again later.");
        }

        Optional<User> maybeUser = userRepository.findByEmailIgnoreCase(email.trim())
                .filter(PasswordResetService::hasInbox);
        if (maybeUser.isEmpty()) {
            // Takes the same time, so you can't tell who has an account.
            passwordEncoder.encode(generateOtp());
            log.info("Password reset requested for unknown email (ignored)");
            return null;
        }

        User user = maybeUser.get();
        tokenRepository.consumeAllForUser(user);

        String otp = generateOtp();
        PasswordResetToken token = new PasswordResetToken();
        token.setUser(user);
        token.setOtpHash(passwordEncoder.encode(otp));
        token.setExpiresAt(Instant.now().plus(otpExpiryMinutes, ChronoUnit.MINUTES));
        token.setConsumed(false);
        token.setAttempts(0);
        token.setCreatedAt(Instant.now());
        tokenRepository.save(token);

        mailService.sendAfterCommit(user.getEmail(), "Your E-Wallet code", """
                Hi %s,

                %s is your code to choose a new E-Wallet password. It works for %d minutes.

                If you didn't ask for this, you can ignore this email. Your password stays the same.
                """.formatted(user.getFirstName(), otp, otpExpiryMinutes));

        log.info("Issued password reset OTP for userId={}", user.getId());
        return exposeOtp ? otp : null;
    }

    /** Demo addresses are made up, so an email to one would only bounce. */
    private static boolean hasInbox(User user) {
        return !user.getEmail().endsWith(DemoService.EMAIL_DOMAIN);
    }

    /**
     * Checks the code without using it up. noRollbackFor is needed because a wrong code
     * throws, and the rollback would also undo the attempt count.
     */
    @Transactional(noRollbackFor = ResponseStatusException.class)
    public void verifyOtp(String email, String otp) {
        validateOtp(email, otp);
    }

    @Transactional(noRollbackFor = ResponseStatusException.class)
    public void confirmReset(String email, String otp, String newPassword) {
        User user = validateOtp(email, otp).getUser();

        user.setPassword(passwordEncoder.encode(newPassword.trim()));
        userRepository.save(user);
        userDetailsCacheEvictor.evictAfterCommit(user.getUsername());

        tokenRepository.consumeAllForUser(user);
        int revoked = refreshTokenRepository.revokeAllForUser(user);

        log.info("Password reset completed for userId={} (revoked {} session(s))", user.getId(), revoked);
    }

    private PasswordResetToken validateOtp(String email, String otp) {
        User user = userRepository.findByEmailIgnoreCase(email.trim())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or expired code"));

        PasswordResetToken token = tokenRepository
                .findTopByUserAndConsumedFalseOrderByCreatedAtDesc(user)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or expired code"));

        if (token.isExpired()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or expired code");
        }

        if (token.getAttempts() >= maxAttempts) {
            token.setConsumed(true);
            tokenRepository.save(token);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many attempts. Request a new code.");
        }

        if (!passwordEncoder.matches(otp.trim(), token.getOtpHash())) {
            token.setAttempts(token.getAttempts() + 1);
            tokenRepository.save(token);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or expired code");
        }

        return token;
    }

    private String generateOtp() {
        StringBuilder sb = new StringBuilder(otpLength);
        for (int i = 0; i < otpLength; i++) {
            sb.append(RANDOM.nextInt(10));
        }
        return sb.toString();
    }
}
