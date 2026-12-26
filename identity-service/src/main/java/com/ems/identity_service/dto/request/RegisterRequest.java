package com.ems.identity_service.dto.request;

import com.ems.identity_service.enums.Role;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RegisterRequest {
    @Email(message = "Email is required and must be valid")
    @NotBlank(message = "Email is required")
    private String email;

    @NotBlank(message = "Username is required")
    private String username;

    @NotBlank(message = "Password is required")
    private String password;

    /**
     * Accepted only so that a caller who sends roles is told no, rather than silently getting
     * an account without them. Registration is public (the gateway does not authenticate it),
     * so roles are never self-chosen: an administrator grants them afterwards through
     * {@code PUT /api/users/{userId}/assignment}. Absent, null and empty are all fine.
     */
    @Size(max = 0, message = "Roles cannot be chosen at registration; an administrator assigns them")
    private List<Role> roles;
}
