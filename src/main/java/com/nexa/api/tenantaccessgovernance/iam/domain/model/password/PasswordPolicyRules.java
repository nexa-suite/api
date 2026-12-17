package com.nexa.api.tenantaccessgovernance.iam.domain.model.password;

import java.text.Normalizer;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/** IAM-owned credential policy used by authentication and invitation flows. */
public final class PasswordPolicyRules {
    public static final int MINIMUM_LENGTH = 12;
    public static final int MAXIMUM_LENGTH = 128;
    /** Maximum UTF-8 input supported by the current BCrypt credential encoder. */
    public static final int MAXIMUM_HASH_INPUT_BYTES = 72;
    private static final Set<String> COMMON_PASSWORDS = Set.of(
            "password", "password123", "123456789012", "qwertyuiop", "letmeinplease", "welcome123", "admin123456");

    private PasswordPolicyRules() { }

    public static boolean isValid(String password) {
        return isValid(password, MINIMUM_LENGTH);
    }

    public static boolean isValid(String password, int minimumLength) {
        int effectiveMinimum = Math.max(MINIMUM_LENGTH, minimumLength);
        if (password == null || password.length() < effectiveMinimum || password.length() > MAXIMUM_LENGTH) return false;
        if (password.codePoints().anyMatch(Character::isISOControl)) return false;
        String normalized = Normalizer.normalize(password, Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
        return COMMON_PASSWORDS.stream().noneMatch(normalized::equals);
    }

    public static boolean fitsHashInput(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length <= MAXIMUM_HASH_INPUT_BYTES;
    }
}
