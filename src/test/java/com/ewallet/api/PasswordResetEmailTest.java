package com.ewallet.api;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The whole reset the way a real person does it, with the code read from the email itself. */
@TestPropertySource(properties = {
        "app.password-reset.expose-otp=false",
        "app.mail.enabled=true",
        "app.mail.from=wallet@test.io",
        "spring.mail.host=localhost"
})
class PasswordResetEmailTest extends ApiTestSupport {

    private static final FakeMailServer MAIL = new FakeMailServer();

    @DynamicPropertySource
    static void mailPort(DynamicPropertyRegistry registry) {
        registry.add("spring.mail.port", MAIL::port);
    }

    @Test
    void theCodeArrivesByEmailAndSetsANewPassword() throws Exception {
        String username = uniqueName();
        signup(signupBody(username, "secret123")).andExpect(status().isCreated());
        String email = username + "@test.io";

        reset("request", Map.of("email", email))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.devOtp").doesNotExist());

        String message = MAIL.next(10);
        assertThat(message).isNotNull()
                .contains("From: E-Wallet <wallet@test.io>")
                .contains("To: " + email)
                .contains("Hi Test,");
        Matcher code = Pattern.compile("(\\d{6}) is your code").matcher(message);
        assertThat(code.find()).isTrue();

        reset("verify", Map.of("email", email, "otp", code.group(1))).andExpect(status().isOk());
        reset("confirm", Map.of("email", email, "otp", code.group(1), "newPassword", "changed456"))
                .andExpect(status().isOk());

        login(username, "secret123").andExpect(status().isUnauthorized());
        login(username, "changed456").andExpect(status().isOk());
        // Used up: the same code can't change the password again.
        reset("confirm", Map.of("email", email, "otp", code.group(1), "newPassword", "again789"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void anUnknownEmailLooksTheSameAndSendsNothing() throws Exception {
        reset("request", Map.of("email", uniqueName() + "@test.io")).andExpect(status().isOk());
        assertThat(MAIL.next(1)).isNull();
    }

    @Test
    void aMailProblemDoesNotShowWhoHasAnAccount() throws Exception {
        String username = uniqueName();
        signup(signupBody(username, "secret123")).andExpect(status().isCreated());
        MAIL.rejecting = true;
        try {
            reset("request", Map.of("email", username + "@test.io")).andExpect(status().isOk());
            assertThat(MAIL.nextRefused(10)).contains(username);
        } finally {
            MAIL.rejecting = false;
        }
    }

    private ResultActions reset(String step, Map<String, String> body) throws Exception {
        return mvc.perform(post(API + "/auth/password-reset/" + step)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }
}
