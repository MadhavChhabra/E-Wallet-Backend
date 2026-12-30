package com.ewallet.api;

import com.ewallet.repository.CardRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Closing an account erases the person but never the other side of their payments. */
class DeleteAccountTest extends ApiTestSupport {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13, 'I', 'H', 'D', 'R'};

    @Autowired
    private CardRepository cards;

    private ResultActions close(Session s, String password) throws Exception {
        return mvc.perform(authed(delete(API + "/users/me"), s)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(password == null ? Map.of() : Map.of("password", password))));
    }

    private ResultActions pay(Session from, String fromIban, String toIban, int amount) throws Exception {
        return postJson("/bank-accounts/transfer", from, Map.of(
                "fromBankAccountIban", fromIban, "toBankAccountIban", toIban,
                "amount", amount, "typeId", 1, "description", "Lunch"));
    }

    @Test
    void theWrongPasswordOrNoneChangesNothing() throws Exception {
        Session s = signupAndLogin("secret123");

        close(s, "not-it").andExpect(status().isBadRequest());
        close(s, null).andExpect(status().isBadRequest());
        mvc.perform(authed(delete(API + "/users/me"), s)).andExpect(status().isBadRequest());

        login(s.username(), "secret123").andExpect(status().isOk());
    }

    @Test
    void itEndsEverySessionAndFreesTheUsernameAndEmail() throws Exception {
        String username = uniqueName();
        signup(signupBody(username, "secret123")).andExpect(status().isCreated());
        JsonNode data = dataOf(login(username, "secret123"));
        Session s = new Session(data.path("id").asLong(), username, data.path("token").asText());
        mvc.perform(authed(get(API + "/users/me"), s)).andExpect(status().isOk());

        close(s, "secret123").andExpect(status().isNoContent());

        mvc.perform(authed(get(API + "/users/me"), s)).andExpect(status().isUnauthorized());
        mvc.perform(post(API + "/auth/refresh-token")
                        .header("Authorization", "Bearer " + data.path("refreshToken").asText()))
                .andExpect(status().isUnauthorized());
        login(username, "secret123").andExpect(status().isUnauthorized());

        signup(signupBody(username, "another456")).andExpect(status().isCreated());
        assertThat(dataOf(login(username, "another456")).path("id").asLong()).isNotEqualTo(s.userId());
    }

    @Test
    void theOtherPersonKeepsTheirPaymentWithoutTheName() throws Exception {
        Session leaving = demoSession();
        Session friend = demoSession();
        String leavingIban = accounts(leaving).get(0).path("iban").asText();
        String friendIban = accounts(friend).get(0).path("iban").asText();
        pay(leaving, leavingIban, friendIban, 120).andExpect(status().is2xxSuccessful());
        BigDecimal balance = accounts(friend).get(0).path("balance").decimalValue();

        close(leaving, null).andExpect(status().isNoContent());

        assertThat(accounts(friend).get(0).path("balance").decimalValue()).isEqualByComparingTo(balance);
        JsonNode payment = null;
        for (JsonNode tx : transactions(friend)) {
            if (tx.path("fromBankAccount").path("iban").asText().equals(leavingIban)) payment = tx;
        }
        assertThat(payment).isNotNull();
        JsonNode sender = payment.path("fromBankAccount").path("user");
        assertThat(sender.path("firstName").asText() + " " + sender.path("lastName").asText())
                .isEqualTo("Closed account");
        assertThat(sender.path("closed").asBoolean()).isTrue();
        assertThat(payment.path("toBankAccount").path("user").path("closed").asBoolean(true)).isFalse();
        assertThat(payment.toString()).doesNotContain(leaving.username());
    }

    @Test
    void nobodyCanPayAClosedAccount() throws Exception {
        Session leaving = demoSession();
        Session friend = demoSession();
        String leavingIban = accounts(leaving).get(0).path("iban").asText();
        JsonNode friendAccount = accounts(friend).get(0);
        close(leaving, null).andExpect(status().isNoContent());

        mvc.perform(authed(get(API + "/bank-accounts/iban/" + leavingIban), friend))
                .andExpect(status().isNotFound());
        pay(friend, friendAccount.path("iban").asText(), leavingIban, 10).andExpect(status().isNotFound());

        assertThat(accounts(friend).get(0).path("balance").decimalValue())
                .isEqualByComparingTo(friendAccount.path("balance").decimalValue());
    }

    @Test
    void thePhotoGoesUnlessSomeoneElseUsesIt() throws Exception {
        Session s = signupAndLogin("secret123");
        Session other = signupAndLogin("secret123");
        String mine = uploadPhoto(s);
        String shared = uploadPhoto(other);
        putJson("/users/me/profile-image", s, Map.of("filename", mine)).andExpect(status().isOk());
        putJson("/users/me/profile-image", other, Map.of("filename", shared)).andExpect(status().isOk());

        Session copycat = signupAndLogin("secret123");
        putJson("/users/me/profile-image", copycat, Map.of("filename", shared)).andExpect(status().isOk());

        close(s, "secret123").andExpect(status().isNoContent());
        close(copycat, "secret123").andExpect(status().isNoContent());

        mvc.perform(get(API + "/images/" + mine)).andExpect(status().isNotFound());
        mvc.perform(get(API + "/images/" + shared)).andExpect(status().isOk());
    }

    @Test
    void savedCardsAreErased() throws Exception {
        Session s = signupAndLogin("secret123");
        postJson("/cards", s, Map.of("cardHolderName", "Test User", "cardNumber", "4111111111111111",
                "expiryDate", "12/40", "cvv", "123")).andExpect(status().isCreated());

        close(s, "secret123").andExpect(status().isNoContent());

        assertThat(cards.findByUserId(s.userId())).isEmpty();
    }

    @Test
    void theProfileSaysWhetherThereIsAPassword() throws Exception {
        assertThat(profile(signupAndLogin("secret123")).path("hasPassword").asBoolean()).isTrue();
        assertThat(profile(demoSession()).path("hasPassword").asBoolean(true)).isFalse();
    }

    private JsonNode profile(Session s) throws Exception {
        return dataOf(mvc.perform(authed(get(API + "/users/me"), s)));
    }

    private String uploadPhoto(Session s) throws Exception {
        return dataOf(mvc.perform(multipart(API + "/images")
                .file(new MockMultipartFile("file", "me.png", "image/png", PNG))
                .header("Authorization", "Bearer " + s.token()))).path("filename").asText();
    }
}
