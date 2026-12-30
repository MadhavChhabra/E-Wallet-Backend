package com.ewallet.dto.response;

import lombok.Data;

import java.util.Set;

/**
 * Data Transfer Object for User response
 */
@Data
public class UserResponse {

    private Long id;
    private String firstName;
    private String lastName;
    private String username;
    private String email;
    private String fullName;
    private String profileImageUrl;
    /** False for Google and demo users, who never chose one. */
    private boolean hasPassword;
    private Set<RoleResponse> roles;
}
