package org.researchzosho.client;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A protocol error: {@link #code} is stable (not_found, forbidden, no_sources, invalid_args, unavailable, declined, confirm, rate_limited).
 * One code is the client's own: {@code stopped}, a quick answer or a draft check whose waiting thread was interrupted, which closed its
 * connection and so stopped the call at the library.
 */
public final class LibraryException extends RuntimeException {
    public final String code;
    public final int status;

    /**
     * The error as the library sent it, when it sent one: beside code and message, what a refusal carries as data (a {@code confirm} for a
     * comic lists under {@code comic_helper} what setting the comic helper up fetches). Null for a failure the library did not answer.
     */
    public final JsonNode error;

    public LibraryException(String code, int status, String message) { this(code, status, message, null); }

    public LibraryException(String code, int status, String message, JsonNode error) {
        super(message);
        this.code = code;
        this.status = status;
        this.error = error;
    }
}
