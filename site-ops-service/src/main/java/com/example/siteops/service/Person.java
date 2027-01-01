package com.example.siteops.service;

import java.util.UUID;

/**
 * Someone who can hold, assign or approve tasks.
 *
 * @param phone     digits only, country code first, no plus sign
 * @param managerId who their unfinished tasks are handed up to; null at the top
 */
public record Person(UUID id, UUID orgId, String fullName, String phone, UUID managerId, boolean active) {
}
