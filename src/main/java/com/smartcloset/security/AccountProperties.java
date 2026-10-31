package com.smartcloset.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Registration mode and abuse limits (docs/design/2026-10-19-用户账号：注册、资料与管理设计.md 第十一节). */
@ConfigurationProperties("closet.account")
public record AccountProperties(Registration registration, Integer loginMaxFailures, Integer loginMaxFailuresPerAddress,
        Integer registerPerAddressHourly, Integer loginMaxFailuresPerAccount) {
    public enum Registration { CLOSED, INVITE, OPEN }
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public AccountProperties {
        if (registration == null) registration = Registration.INVITE;
        if (loginMaxFailures == null) loginMaxFailures = 5;
        if (loginMaxFailuresPerAddress == null) loginMaxFailuresPerAddress = 20;
        if (registerPerAddressHourly == null) registerPerAddressHourly = 5;
        // Username across all addresses (issue #123): looser than username + address so strangers cannot lock an account
        // with a few guesses, but still a cap against brute force spread over many addresses.
        if (loginMaxFailuresPerAccount == null) loginMaxFailuresPerAccount = 10 * loginMaxFailures;
    }
    public AccountProperties(Registration registration, Integer loginMaxFailures, Integer loginMaxFailuresPerAddress, Integer registerPerAddressHourly) {
        this(registration, loginMaxFailures, loginMaxFailuresPerAddress, registerPerAddressHourly, null);
    }
}
