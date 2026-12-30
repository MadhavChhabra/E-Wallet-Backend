package com.ewallet.dto.request;

import lombok.Data;

/**
 * Closing your own account. The password is needed only from users who have one.
 */
@Data
public class DeleteAccountRequest {

    private String password;
}
