package com.ewallet.service;

import com.ewallet.dto.response.RoleResponse;
import com.ewallet.dto.response.UserResponse;
import com.ewallet.exception.NoSuchElementFoundException;
import com.ewallet.model.User;
import com.ewallet.repository.CardRepository;
import com.ewallet.repository.PasswordResetTokenRepository;
import com.ewallet.repository.RefreshTokenRepository;
import com.ewallet.repository.UserRepository;
import com.ewallet.security.CurrentUserService;
import com.ewallet.security.UserDetailsCacheEvictor;
import com.ewallet.service.storage.StorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Service used for User related operations
 */
@Slf4j(topic = "UserService")
@Service
@RequiredArgsConstructor
public class UserService {

    private final UserRepository userRepository;
    private final CurrentUserService currentUserService;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenRepository refreshTokenRepository;
    private final UserDetailsCacheEvictor userDetailsCacheEvictor;
    private final CardRepository cardRepository;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final StorageService storageService;

    /**
     * Fetches a single user reference (entity) by the given id
     *
     * @param id
     * @return User
     */
    public User getReferenceById(long id) {
        return userRepository.getReferenceById(id);
    }

    @Transactional(readOnly = true)
    public UserResponse getCurrentUserProfile() {
        return toResponse(loadCurrentUser());
    }

    @Transactional
    public UserResponse updateProfileImage(String filename) {
        User user = loadCurrentUser();
        user.setProfileImageFilename(filename);
        userRepository.save(user);
        log.info("Updated profile image for userId={}", user.getId());
        return toResponse(user);
    }

    @Transactional
    public void changePassword(String currentPassword, String newPassword) {
        User user = loadCurrentUser();
        if (!passwordEncoder.matches(currentPassword, user.getPassword())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Current password is incorrect");
        }
        user.setPassword(passwordEncoder.encode(newPassword));
        userRepository.save(user);
        userDetailsCacheEvictor.evictAfterCommit(user.getUsername());
        int revoked = refreshTokenRepository.revokeAllForUser(user);
        log.info("Password changed for userId={} (revoked {} session(s))", user.getId(), revoked);
    }

    /**
     * Closes the current user's account for good. Everything personal is erased and every session
     * ends, but the row, its bank accounts and its transactions stay: each payment also belongs to
     * the person on the other side, whose history and balance depend on it. They see "Closed
     * account" from now on. The username and email become free to use again.
     */
    @Transactional
    public void deleteAccount(String password) {
        User user = loadCurrentUser();
        if (user.hasPassword() && (password == null || !passwordEncoder.matches(password, user.getPassword()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password is incorrect");
        }
        String username = user.getUsername();
        String photo = user.getProfileImageFilename();

        refreshTokenRepository.revokeAllForUser(user);
        passwordResetTokenRepository.consumeAllForUser(user);
        cardRepository.deleteByUserId(user.getId());

        String alias = "deleted_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        user.setUsername(alias);
        user.setEmail(alias + "@deleted.invalid");
        user.setFirstName("Closed");
        user.setLastName("account");
        user.setPassword(User.NO_PASSWORD);
        user.setProfileImageFilename(null);
        user.getRoles().clear();
        userRepository.saveAndFlush(user);

        userDetailsCacheEvictor.evictAfterCommit(username);
        // Nothing stops two profiles from naming the same file, so keep it while one still does.
        if (photo != null && !userRepository.existsByProfileImageFilename(photo)) {
            deletePhotoAfterCommit(photo);
        }
        log.info("AUDIT operation=CLOSE_USER userId={}", user.getId());
    }

    /** After the commit, so a failed deletion never loses the photo, and storage can't block it. */
    private void deletePhotoAfterCommit(String filename) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    storageService.delete(filename);
                } catch (RuntimeException e) {
                    log.warn("Could not delete the photo of a closed account: {}", e.getMessage());
                }
            }
        });
    }

    private User loadCurrentUser() {
        return userRepository.findById(currentUserService.getCurrentUserId())
                .orElseThrow(() -> new NoSuchElementFoundException("User not found"));
    }

    private UserResponse toResponse(User user) {
        UserResponse response = new UserResponse();
        response.setId(user.getId());
        response.setFirstName(user.getFirstName());
        response.setLastName(user.getLastName());
        response.setUsername(user.getUsername());
        response.setEmail(user.getEmail());
        response.setFullName(user.getFirstName() + " " + user.getLastName());
        if (user.getProfileImageFilename() != null) {
            response.setProfileImageUrl("/api/v1/images/" + user.getProfileImageFilename());
        }
        response.setHasPassword(user.hasPassword());
        Set<RoleResponse> roles = user.getRoles().stream()
                .map(role -> {
                    RoleResponse rr = new RoleResponse();
                    rr.setId(role.getId());
                    rr.setType(role.getType());
                    return rr;
                })
                .collect(Collectors.toSet());
        response.setRoles(roles);
        return response;
    }
}
