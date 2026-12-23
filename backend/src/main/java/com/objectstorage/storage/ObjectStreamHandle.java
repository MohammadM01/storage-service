package com.objectstorage.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * AutoCloseable handle owning an open streaming download from object storage.
 * Callers MUST close this handle via {@code try-with-resources} on success, disconnect, or error.
 */
public final class ObjectStreamHandle implements AutoCloseable {

    private final InputStream inputStream;
    private final ObjectMetadata metadata;

    public ObjectStreamHandle(InputStream inputStream, ObjectMetadata metadata) {
        this.inputStream = Objects.requireNonNull(inputStream, "inputStream must not be null");
        this.metadata = Objects.requireNonNull(metadata, "metadata must not be null");
    }

    public InputStream inputStream() {
        return inputStream;
    }

    public ObjectMetadata metadata() {
        return metadata;
    }

    @Override
    public void close() throws IOException {
        inputStream.close();
    }
}
