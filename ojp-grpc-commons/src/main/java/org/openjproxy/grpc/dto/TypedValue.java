package org.openjproxy.grpc.dto;

import lombok.Builder;
import lombok.Data;

import java.io.Serializable;

/**
 * Database-specific value carried with an explicit type name (json, jsonb, xml, inet, interval, ...).
 * Exactly one of {@code text} or {@code data} is expected to be set.
 */
@Data
@Builder
public class TypedValue implements Serializable {
    private String typeName;
    private String text;
    private byte[] data;
    private int sqlType;

    public static TypedValue ofText(String typeName, String text) {
        return TypedValue.builder().typeName(typeName).text(text).build();
    }
}
