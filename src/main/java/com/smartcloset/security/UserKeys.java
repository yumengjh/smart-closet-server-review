package com.smartcloset.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Stable pseudonyms shared by analytics and management exports. */
@Component
public class UserKeys {
    public record ManagementKey(String id, String secret) {}

    private final byte[] salt;

    public UserKeys(Environment environment) {
        String configured = environment.getProperty("closet.management.export-salt", "");
        if (!configured.isBlank()) {
            salt = configured.getBytes(StandardCharsets.UTF_8);
        } else {
            salt = Binder.get(environment).bind("closet.management.auth.keys", Bindable.listOf(ManagementKey.class))
                    .orElseGet(java.util.List::of).stream()
                    .map(ManagementKey::secret).filter(secret -> secret != null && !secret.isBlank())
                    .findFirst().map(secret -> hmac(secret.getBytes(StandardCharsets.UTF_8), "closet-export-salt-v1"))
                    .orElse(null);
        }
        if (environment.getProperty("closet.analytics.enabled", Boolean.class, false)
                && environment.getProperty("closet.analytics.identify-enabled", Boolean.class, true)) requireSalt();
    }

    public String userKey(String username) {
        return username == null ? null : HexFormat.of().formatHex(hmac(requireSalt(), username), 0, 8);
    }

    private byte[] requireSalt() {
        if (salt == null) throw new IllegalStateException("请设置 CLOSET_MANAGEMENT_EXPORT_SALT 以生成 userKey。");
        return salt;
    }

    private static byte[] hmac(byte[] key, String value) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
