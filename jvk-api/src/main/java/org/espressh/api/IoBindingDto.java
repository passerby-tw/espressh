package org.espressh.api;

import java.util.Objects;

/** Standard stream bindings ({@code stdin}, {@code stdout}, {@code stderr}) for a spawned JVP. */
public final class IoBindingDto {
    public final StreamBindingDto stdin;
    public final StreamBindingDto stdout;
    public final StreamBindingDto stderr;

    public IoBindingDto(
            StreamBindingDto stdin, StreamBindingDto stdout, StreamBindingDto stderr) {
        this.stdin = Objects.requireNonNull(stdin, "stdin");
        this.stdout = Objects.requireNonNull(stdout, "stdout");
        this.stderr = Objects.requireNonNull(stderr, "stderr");
        if (stdin.append) {
            throw new IllegalArgumentException("stdin binding cannot use append mode");
        }
    }

    public static IoBindingDto inheritAll() {
        return new IoBindingDto(
                StreamBindingDto.inherit(),
                StreamBindingDto.inherit(),
                StreamBindingDto.inherit());
    }

    public static IoBindingDto backgroundDefault() {
        return new IoBindingDto(
                StreamBindingDto.discard(),
                StreamBindingDto.inherit(),
                StreamBindingDto.inherit());
    }
}
