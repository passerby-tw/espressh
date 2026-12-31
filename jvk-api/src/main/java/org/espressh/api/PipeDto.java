package org.espressh.api;

/** Opaque caller-scoped pipe endpoint pair allocated by JVK. */
public record PipeDto(long readEnd, long writeEnd) {
    public PipeDto {
        if (readEnd <= 0 || writeEnd <= 0 || readEnd == writeEnd) {
            throw new IllegalArgumentException("Invalid pipe endpoints");
        }
    }
}
