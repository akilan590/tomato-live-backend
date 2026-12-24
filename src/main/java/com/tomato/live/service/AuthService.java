package com.tomato.live.service;

import com.tomato.live.dto.LoginRequest;
import com.tomato.live.dto.LoginResponse;
import com.tomato.live.dto.RegisterRequest;
import com.tomato.live.dto.UserResponse;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.UserRepository;
import com.tomato.live.security.JwtService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Locale;
import java.util.UUID;

@Service
public class AuthService {
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final JwtService tokens;
    private final String dummyHash;

    public AuthService(UserRepository users, PasswordEncoder passwords, JwtService tokens) {
        this.users = users;
        this.passwords = passwords;
        this.tokens = tokens;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    public UserResponse register(RegisterRequest request) {
        return UserResponse.from(createAccount(request.name(), request.email(), request.password(), UserRole.CUSTOMER));
    }

    User createAccount(String name, String rawEmail, String password, UserRole role) {
        checkPasswordLength(password);
        String email = rawEmail.strip().toLowerCase(Locale.ROOT);
        if (users.existsByEmail(email)) {
            throw duplicateEmail();
        }

        User user = new User(name.strip(), email, passwords.encode(password), role);
        try {
            return users.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            // PostgreSQL reports a unique violation if a concurrent registration won the race.
            if (ex.getMostSpecificCause() instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
                throw duplicateEmail();
            }
            throw ex;
        }
    }

    public LoginResponse login(LoginRequest request) {
        checkPasswordLength(request.password());
        User user = users.findByEmail(request.email().toLowerCase(Locale.ROOT)).orElse(null);
        // Run BCrypt even when the account does not exist.
        String hash = user == null ? dummyHash : user.getPasswordHash();
        if (!passwords.matches(request.password(), hash) || user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid email or password");
        }
        return new LoginResponse(tokens.issue(user), UserResponse.from(user));
    }

    private void checkPasswordLength(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password exceeds 72 UTF-8 bytes");
        }
    }

    private ResponseStatusException duplicateEmail() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Email already registered");
    }
}
