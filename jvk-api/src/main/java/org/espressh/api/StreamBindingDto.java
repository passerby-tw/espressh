package org.espressh.api;

import java.util.Objects;

/** Value projection for binding a single standard stream ({@code stdin}, {@code stdout}, {@code stderr}). */
public final class StreamBindingDto {
    public static final String INHERIT = "INHERIT";
    public static final String NULL = "NULL";
    public static final String FILE = "FILE";
    public static final String PIPE = "PIPE";

    public final String mode;
    public final String path;
    public final boolean append;
    public final long endpointId;

    public StreamBindingDto(String mode, String path, boolean append, long endpointId) {
        this.mode = Objects.requireNonNull(mode, "mode");
        switch (mode) {
            case INHERIT, NULL -> {
                if (path != null || append || endpointId != 0L) {
                    throw new IllegalArgumentException(mode + " takes no path or endpoint");
                }
            }
            case FILE -> {
                if (path == null || path.isEmpty() || endpointId != 0L) {
                    throw new IllegalArgumentException("FILE requires a non-empty path");
                }
            }
            case PIPE -> {
                if (endpointId <= 0L || path != null || append) {
                    throw new IllegalArgumentException("PIPE requires a positive endpointId");
                }
            }
            default -> throw new IllegalArgumentException("Unsupported stream binding mode: " + mode);
        }
        this.path = path;
        this.append = append;
        this.endpointId = endpointId;
    }

    public static StreamBindingDto inherit() {
        return new StreamBindingDto(INHERIT, null, false, 0L);
    }

    public static StreamBindingDto discard() {
        return new StreamBindingDto(NULL, null, false, 0L);
    }

    public static StreamBindingDto file(String path, boolean append) {
        return new StreamBindingDto(FILE, path, append, 0L);
    }

    public static StreamBindingDto pipe(long endpointId) {
        return new StreamBindingDto(PIPE, null, false, endpointId);
    }
}
