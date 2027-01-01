package com.example.siteops.service;

/**
 * A stored photo or file attached to a completion report. The bytes are already
 * in our object storage when this is created.
 */
public record EvidenceRef(String objectKey, String sha256, String mimeType, long sizeBytes) {
}
