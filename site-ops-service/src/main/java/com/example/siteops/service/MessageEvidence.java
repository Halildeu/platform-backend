package com.example.siteops.service;

/**
 * A photo or file that stays in the chat it was sent in: the provider's id of
 * that message is the reference.
 */
public record MessageEvidence(String channel, String providerMessageId, String mimeType) {
}
