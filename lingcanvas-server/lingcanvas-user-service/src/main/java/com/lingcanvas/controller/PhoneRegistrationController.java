package com.lingcanvas.controller;

import com.lingcanvas.common.ApiResponse;
import com.lingcanvas.service.UserService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@Profile("ai")
@RestController
public class PhoneRegistrationController {
    private final UserService users;

    public PhoneRegistrationController(UserService users) {
        this.users = users;
    }

    // The signed operation distinguishes an explicit signup from an ordinary login.
    public record Registration(
            @NotBlank String code,
            @NotBlank @Pattern(regexp = "register") String operation,
            @NotBlank @Pattern(regexp = "1[0-9]{10}") String mobile,
            @NotBlank @Size(min = 8, max = 128) String password) {}

    @PostMapping("/user/register/phone")
    public ApiResponse<Boolean> register(@Valid @RequestBody Registration input) {
        users.registerByPhone(input.mobile(), input.password());
        return ApiResponse.ok(true);
    }
}
