package com.ewallet.dto.response;

import lombok.Data;

/** The other person in a transaction. Leaves out their balance, email and roles. */
@Data
public class TransactionPartyResponse {

    private Long id;
    private String iban;
    private String name;
    private Owner user;

    @Data
    public static class Owner {
        private Long id;
        private String username;
        private String firstName;
        private String lastName;
        /** They deleted their account, so they can't be paid again. */
        private boolean closed;
    }
}
