package com.api.flashlearn.integration;

import static org.junit.Assert.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.api.flashlearn.repositories.PasswordResetTokenRepository;
import com.api.flashlearn.repositories.UserRepository;
import com.api.flashlearn.services.EmailService;
import com.api.flashlearn.services.JwtService;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers // enables Testcontainers integration with JUnit
class AuthTest {
        @Container
        private static MySQLContainer<?> mysql = new MySQLContainer<>(DockerImageName.parse("mysql:8.0"))
                        .withDatabaseName("flashlearn_test")
                        .withUsername("testname")
                        .withPassword("testpassword");

        @DynamicPropertySource
        // provide Spring configure information to access instance instantiated above.
        static void configureProperties(
                        DynamicPropertyRegistry registry) {
                registry.add(
                                "spring.datasource.url",
                                mysql::getJdbcUrl);

                registry.add(
                                "spring.datasource.username",
                                mysql::getUsername);

                registry.add(
                                "spring.datasource.password",
                                mysql::getPassword);
        }

        @Autowired
        private MockMvc mockMvc;

        @Autowired
        private UserRepository userRepository;

        @Autowired
        private PasswordResetTokenRepository passwordResetTokenRepository;

        @Autowired
        private PasswordEncoder passwordEncoder;

        @Autowired
        private JwtService jwtService;

        // External service: don't send real emails during tests
        @MockitoBean
        private EmailService emailService;

        // ---------- Test setup ----------

        @BeforeEach
        void cleanDatabase() {
                passwordResetTokenRepository.deleteAll();
                userRepository.deleteAll();

                clearInvocations(emailService);
        }

        // REGISTRATION

        @Test
        void register_shouldCreateUnverifiedUser() throws Exception {

                mockMvc.perform(post("/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "new@example.com",
                                                    "name": "New User",
                                                    "password": "password123"
                                                }
                                                """))
                                .andExpect(status().isCreated())
                                .andExpect(header().exists("Location"))
                                .andExpect(jsonPath("$.email").value("new@example.com"))
                                .andExpect(jsonPath("$.name").value("New User"));

                var user = userRepository
                                .findByEmail("new@example.com")
                                .orElseThrow();

                assertFalse(user.isEnabled());
                assertTrue(passwordEncoder.matches(
                                "password123", user.getPassword()));

                assertNotNull(user.getVerificationCode());
                assertNotNull(user.getCodeExpiryTime());

                verify(emailService).sendEmail(
                                eq("new@example.com"),
                                eq("Account Verification"),
                                argThat(body -> body.contains("VERIFICATION CODE ")));
        }

        @Test
        void register_shouldRejectInvalidRequest() throws Exception {

                mockMvc.perform(post("/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "invalid-email",
                                                    "name": "",
                                                    "password": ""
                                                }
                                                """))
                                .andExpect(status().isBadRequest());

                assertEquals(0, userRepository.count());
                verifyNoInteractions(emailService);
        }

        @Test
        void register_shouldRejectEmailAlreadyUsedByVerifiedUser()
                        throws Exception {

                registerAndVerify(
                                "existing@example.com",
                                "Existing User",
                                "password123");

                mockMvc.perform(post("/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "existing@example.com",
                                                    "name": "Another User",
                                                    "password": "password123"
                                                }
                                                """))
                                .andExpect(status().isBadRequest())
                                .andExpect(jsonPath("$.error")
                                                .value("Email is already in use"));

                assertEquals(1, userRepository.count());
        }

        @Test
        void register_shouldUpdateExistingUnverifiedAccount()
                        throws Exception {

                register(
                                "pending@example.com",
                                "Old Name",
                                "oldpassword");

                mockMvc.perform(post("/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "pending@example.com",
                                                    "name": "Updated Name",
                                                    "password": "newpassword123"
                                                }
                                                """))
                                .andExpect(status().isCreated());

                var user = userRepository
                                .findByEmail("pending@example.com")
                                .orElseThrow();

                assertEquals(1, userRepository.count());
                assertFalse(user.isEnabled());
                assertTrue(passwordEncoder.matches(
                                "newpassword123", user.getPassword()));

                verify(emailService, times(2)).sendEmail(
                                eq("pending@example.com"),
                                eq("Account Verification"),
                                any(String.class));
        }

        // EMAIL VERIFICATION

        @Test
        void verifyUser_shouldEnableAccountAndClearVerificationData()
                        throws Exception {

                String code = register(
                                "verify@example.com",
                                "Verify User",
                                "password123");

                mockMvc.perform(post("/auth/verify-user")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "verify@example.com",
                                                    "verificationCode": "%s"
                                                }
                                                """.formatted(code)))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.message")
                                                .value("Account verified successfully"));

                var user = userRepository
                                .findByEmail("verify@example.com")
                                .orElseThrow();

                assertTrue(user.isEnabled());
                assertNull(user.getVerificationCode());
                assertNull(user.getCodeExpiryTime());
        }

        @Test
        void verifyUser_shouldRejectIncorrectVerificationCode()
                        throws Exception {

                register(
                                "wrong-code@example.com",
                                "Wrong Code User",
                                "password123");

                mockMvc.perform(post("/auth/verify-user")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "wrong-code@example.com",
                                                    "verificationCode": "000000"
                                                }
                                                """))
                                .andExpect(status().isUnauthorized());

                var user = userRepository
                                .findByEmail("wrong-code@example.com")
                                .orElseThrow();

                assertFalse(user.isEnabled());
        }

        @Test
        void verifyUser_shouldRejectAlreadyVerifiedUser()
                        throws Exception {

                String code = registerAndVerify(
                                "verified@example.com",
                                "Verified User",
                                "password123");

                mockMvc.perform(post("/auth/verify-user")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "verified@example.com",
                                                    "verificationCode": "%s"
                                                }
                                                """.formatted(code)))
                                .andExpect(status().isUnauthorized());
        }

        // LOGIN

        @Test
        void login_shouldReturnAccessTokenAndRefreshCookie()
                        throws Exception {

                registerAndVerify(
                                "login@example.com",
                                "Login User",
                                "password123");

                mockMvc.perform(post("/auth/login")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "login@example.com",
                                                    "password": "password123"
                                                }
                                                """))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.token").isNotEmpty())
                                .andExpect(cookie().exists("refreshToken"))
                                .andExpect(cookie().httpOnly("refreshToken", true))
                                .andExpect(cookie().secure("refreshToken", true))
                                .andExpect(cookie().path(
                                                "refreshToken", "/auth/refresh"));
        }

        @Test
        void login_shouldRejectIncorrectPassword()
                        throws Exception {

                registerAndVerify(
                                "bad-login@example.com",
                                "Bad Login User",
                                "password123");

                mockMvc.perform(post("/auth/login")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "bad-login@example.com",
                                                    "password": "incorrect"
                                                }
                                                """))
                                .andExpect(status().isUnauthorized());
        }

        @Test
        void login_shouldRejectUnverifiedAccount() throws Exception {
                register("unverified@example.com", "Unverified User", "password123");
                mockMvc.perform(post("/auth/login")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                        "email": "unverified@example.com",
                                                        "password": "password123"
                                                }
                                                """))
                                .andExpect(status().isForbidden());
        }

        // REFRESH TOKEN

        @Test
        void refresh_shouldReturnNewAccessTokenForValidToken()
                        throws Exception {

                registerAndVerify(
                                "refresh@example.com",
                                "Refresh User",
                                "password123");

                var user = userRepository
                                .findByEmail("refresh@example.com")
                                .orElseThrow();

                String refreshToken = jwtService.generateRefreshToken(user).toString();

                mockMvc.perform(post("/auth/refresh")
                                .cookie(new jakarta.servlet.http.Cookie(
                                                "refreshToken", refreshToken)))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.token").isNotEmpty());
        }

        @Test
        void refresh_shouldRejectInvalidToken()
                        throws Exception {

                mockMvc.perform(post("/auth/refresh")
                                .cookie(new jakarta.servlet.http.Cookie(
                                                "refreshToken", "invalid-token")))
                                .andExpect(status().isUnauthorized());
        }

        // PASSWORD RESET

        @Test
        void verifyEmailForPasswordReset_shouldCreateToken()
                        throws Exception {

                register(
                                "reset-request@example.com",
                                "Reset User",
                                "password123");

                var result = mockMvc.perform(
                                post("/auth/verify-email-for-password-reset")
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("""
                                                                {
                                                                    "email": "reset-request@example.com"
                                                                }
                                                                """))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.id").isNotEmpty())
                                .andExpect(jsonPath("$.token").isNotEmpty())
                                .andExpect(jsonPath("$.userId").isNotEmpty())
                                .andReturn();

                var json = new com.fasterxml.jackson.databind.ObjectMapper()
                                .readTree(result.getResponse().getContentAsString());

                Long tokenId = json.get("id").asLong();

                assertTrue(passwordResetTokenRepository
                                .findById(tokenId).isPresent());
        }

        @Test
        void resetPassword_shouldUpdatePasswordForValidToken()
                        throws Exception {

                register(
                                "reset-success@example.com",
                                "Reset User",
                                "oldpassword");

                var tokenResponse = mockMvc.perform(
                                post("/auth/verify-email-for-password-reset")
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("""
                                                                {
                                                                    "email": "reset-success@example.com"
                                                                }
                                                                """))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString();

                var json = new com.fasterxml.jackson.databind.ObjectMapper()
                                .readTree(tokenResponse);

                Long tokenId = json.get("id").asLong();
                Long userId = json.get("userId").asLong();
                String token = json.get("token").asText();

                mockMvc.perform(post(
                                "/auth/reset-password/{userId}/{tokenId}",
                                userId,
                                tokenId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "token": "%s",
                                                    "newPassword": "newpassword123",
                                                    "confirmPassword": "newpassword123"
                                                }
                                                """.formatted(token)))
                                .andExpect(status().isOk());

                var user = userRepository
                                .findByEmail("reset-success@example.com")
                                .orElseThrow();

                assertTrue(passwordEncoder.matches(
                                "newpassword123", user.getPassword()));

                assertFalse(passwordEncoder.matches(
                                "oldpassword", user.getPassword()));
        }

        @Test
        void resetPassword_shouldRejectMismatchedPasswords()
                        throws Exception {

                register(
                                "reset-mismatch@example.com",
                                "Reset User",
                                "oldpassword");

                var user = userRepository
                                .findByEmail("reset-mismatch@example.com")
                                .orElseThrow();

                mockMvc.perform(post(
                                "/auth/reset-password/{userId}/{tokenId}",
                                user.getId(),
                                999L)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "token": "some-token",
                                                    "newPassword": "newpassword123",
                                                    "confirmPassword": "differentpassword"
                                                }
                                                """))
                                .andExpect(status().isBadRequest());

                assertTrue(passwordEncoder.matches(
                                "oldpassword", user.getPassword()));
        }

        @Test
        void resetPassword_shouldReturn404WhenTokenDoesNotExist()
                        throws Exception {

                register(
                                "reset-missing-token@example.com",
                                "Reset User",
                                "oldpassword");

                var user = userRepository
                                .findByEmail("reset-missing-token@example.com")
                                .orElseThrow();

                mockMvc.perform(post(
                                "/auth/reset-password/{userId}/{tokenId}",
                                user.getId(),
                                999999L)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "token": "does-not-exist",
                                                    "newPassword": "newpassword123",
                                                    "confirmPassword": "newpassword123"
                                                }
                                                """))
                                .andExpect(status().isNotFound());
        }

        // RESEND VERIFICATION CODE

        @Test
        void resend_shouldSendNewVerificationCode()
                        throws Exception {

                register(
                                "resend@example.com",
                                "Resend User",
                                "password123");

                mockMvc.perform(post("/auth/resend")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "resend@example.com"
                                                }
                                                """))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.message")
                                                .value("Verification code sent"));

                verify(emailService, times(2)).sendEmail(
                                eq("resend@example.com"),
                                eq("Account Verification"),
                                any(String.class));
        }

        @Test
        void resend_shouldRejectVerifiedUser()
                        throws Exception {

                registerAndVerify(
                                "resend-verified@example.com",
                                "Verified User",
                                "password123");

                mockMvc.perform(post("/auth/resend")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "resend-verified@example.com"
                                                }
                                                """))
                                .andExpect(status().isUnauthorized());
        }

        // LOGOUT

        @Test
        void logout_shouldClearRefreshCookie()
                        throws Exception {

                mockMvc.perform(post("/auth/logout"))
                                .andExpect(status().isNoContent())
                                .andExpect(cookie().exists("refreshToken"))
                                .andExpect(cookie().maxAge("refreshToken", 0))
                                .andExpect(cookie().httpOnly("refreshToken", true))
                                .andExpect(cookie().secure("refreshToken", true))
                                .andExpect(cookie().path(
                                                "refreshToken", "/auth/refresh"));
        }

        // HELPER METHODS

        private String register(
                        String email,
                        String name,
                        String password) throws Exception {

                mockMvc.perform(post("/auth/register")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "%s",
                                                    "name": "%s",
                                                    "password": "%s"
                                                }
                                                """.formatted(email, name, password)))
                                .andExpect(status().isCreated());

                return getVerificationCode(email);
        }

        private String registerAndVerify(
                        String email,
                        String name,
                        String password) throws Exception {

                String code = register(email, name, password);

                mockMvc.perform(post("/auth/verify-user")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                                {
                                                    "email": "%s",
                                                    "verificationCode": "%s"
                                                }
                                                """.formatted(email, code)))
                                .andExpect(status().isOk());

                return code;
        }

        private String getVerificationCode(String email) throws Exception {

                ArgumentCaptor<String> bodyCaptor = ArgumentCaptor.forClass(String.class);

                verify(emailService, atLeastOnce()).sendEmail(
                                eq(email),
                                eq("Account Verification"),
                                bodyCaptor.capture());

                String emailBody = bodyCaptor.getValue();

                Matcher matcher = Pattern.compile(
                                "VERIFICATION CODE (\\d{6})").matcher(emailBody);

                assertTrue(matcher.find(),
                                "Expected a six-digit verification code in the email");

                return matcher.group(1);
        }
}
