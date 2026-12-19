package io.github.sukhmanaulakh18.streamcore.engine.protocol;

/** Either an error (errorCode != NONE, message set, response null) or a response (message null). */
public record DecodedResponse(int correlationId, ErrorCode errorCode, String message, Response response) {}
