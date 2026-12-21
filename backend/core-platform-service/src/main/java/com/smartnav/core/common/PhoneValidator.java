package com.smartnav.core.common;

import com.smartnav.core.web.error.ApiException;
import org.springframework.http.HttpStatus;

import java.util.regex.Pattern;

public final class PhoneValidator {

    private static final Pattern E164 = Pattern.compile("^\\+[1-9]\\d{7,14}$");
    private static final Pattern STRIP_CHARS = Pattern.compile("[\\s\\-()]");

    private PhoneValidator() {}

    public static String normalizeAndValidate(String rawPhone, String fieldName) {
        if (rawPhone == null || rawPhone.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    "Missing required field: " + fieldName + ".", "core-platform-service", false);
        }
        String normalized = STRIP_CHARS.matcher(rawPhone.trim()).replaceAll("");
        if (!E164.matcher(normalized).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    "Invalid E.164 phone number for " + fieldName + ". Must start with + and contain 8-15 digits.",
                    "core-platform-service", false);
        }
        return normalized;
    }

    public static String normalizeOptional(String rawPhone, String fieldName) {
        if (rawPhone == null || rawPhone.isBlank()) {
            return null;
        }
        return normalizeAndValidate(rawPhone, fieldName);
    }

    public static boolean isValid(String rawPhone) {
        if (rawPhone == null || rawPhone.isBlank()) {
            return false;
        }
        return E164.matcher(STRIP_CHARS.matcher(rawPhone.trim()).replaceAll("")).matches();
    }
}
