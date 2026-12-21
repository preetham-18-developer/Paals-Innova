package com.smartnav.core.common;

import com.smartnav.core.web.error.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PhoneValidatorTest {

    @Test
    void normalizesValidFormattedE164() {
        assertEquals("+919876543210", PhoneValidator.normalizeAndValidate("+91 98765-43210", "phoneNumber"));
        assertEquals("+14155238886", PhoneValidator.normalizeAndValidate("+1 (415) 523-8886", "phoneNumber"));
    }

    @Test
    void rejectsMissingCountryCodeOrShortNumber() {
        ApiException ex1 = assertThrows(ApiException.class,
                () -> PhoneValidator.normalizeAndValidate("9876543210", "phoneNumber"));
        assertEquals(HttpStatus.BAD_REQUEST, ex1.getStatus());

        ApiException ex2 = assertThrows(ApiException.class,
                () -> PhoneValidator.normalizeAndValidate("+1234", "phoneNumber"));
        assertEquals(HttpStatus.BAD_REQUEST, ex2.getStatus());
    }

    @Test
    void handlesOptionalBlankPhone() {
        assertNull(PhoneValidator.normalizeOptional("   ", "phoneNumber"));
        assertNull(PhoneValidator.normalizeOptional(null, "phoneNumber"));
    }
}
