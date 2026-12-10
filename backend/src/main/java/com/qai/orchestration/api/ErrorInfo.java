package com.qai.orchestration.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Map;

/** Failure description (contract: common.schema.json#/$defs/ErrorInfo). */
public record ErrorInfo(
    @NotBlank @Pattern(regexp = "^[A-Z][A-Z0-9_]{2,63}$") String code,
    @NotBlank @Size(max = 2000) String message,
    boolean retryable,
    Map<String, Object> details
) {
    public static ErrorInfo of(String code, String message, boolean retryable) {
        return new ErrorInfo(code, message, retryable, null);
    }
}
