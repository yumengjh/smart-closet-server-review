package com.smartcloset.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** Password byte limit (#155) and username shape (#164) shared by every entry that creates or changes an account. */
class AccountRulesTest {
    final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(4);

    @Test void passwordLimitIsCountedInUtf8BytesExactlyLikeBcrypt() {
        String ascii72 = "a".repeat(72), ascii73 = "a".repeat(73);
        ClosetAccountService.checkPassword(ascii72);
        assertTrue(bcrypt.matches(ascii72, bcrypt.encode(ascii72)), "everything the policy accepts must be encodable");
        assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.checkPassword(ascii73));
        assertThrows(IllegalArgumentException.class, () -> bcrypt.encode(ascii73), "the encoder limit the policy mirrors");
        // 24 × 3 bytes = 72, 25 × 3 bytes = 75
        ClosetAccountService.checkPassword("密".repeat(24));
        bcrypt.encode("密".repeat(24));
        var chinese = assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.checkPassword("密".repeat(25)));
        assertTrue(chinese.getMessage().contains("72 字节"), chinese.getMessage());
        // emoji: 4 bytes each, two UTF-16 units; 18 × 4 = 72
        ClosetAccountService.checkPassword("🐟".repeat(18));
        bcrypt.encode("🐟".repeat(18));
        assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.checkPassword("🐟".repeat(18) + "a"));
        // the lower bound counts characters, an emoji is one
        assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.checkPassword("🐟".repeat(11)));
        ClosetAccountService.checkPassword("🐟".repeat(12));
        assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.checkPassword("short"));
        assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.checkPassword(null));
    }

    @Test void longPasswordsAtLoginJustDoNotMatch() {
        var encoder = new SecurityConfiguration().passwordEncoder();
        String legacy = bcrypt.encode("LegacyPassword123!");
        assertTrue(encoder.matches("LegacyPassword123!", legacy), "existing BCrypt hashes keep working");
        assertFalse(encoder.matches("a".repeat(200), legacy), "matching never throws, so login stays a plain 401");
        // Plain BCrypt ignores everything after byte 72; the application encoder refuses such input instead.
        String full = bcrypt.encode("a".repeat(72));
        assertTrue(bcrypt.matches("a".repeat(80), full));
        assertTrue(encoder.matches("a".repeat(72), full));
        assertFalse(encoder.matches("a".repeat(73), full));
    }

    @Test void newUsernamesCannotBeUrlDotSegments() {
        for (String bad : java.util.List.of("..", "...", "a..b", "ab..", "..ab")) {
            var e = assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.checkUsername(bad), bad);
            assertTrue(e.getMessage().contains("连续的点"), e.getMessage());
        }
        for (String good : java.util.List.of("a.b", "a.b.c", ".ab", "ab.", "a_b-c", "Alice")) ClosetAccountService.checkUsername(good);
        assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.checkUsername("a"));
        assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.checkUsername("__preset__"));
    }
}
