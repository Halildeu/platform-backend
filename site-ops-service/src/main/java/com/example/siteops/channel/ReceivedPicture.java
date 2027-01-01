package com.example.siteops.channel;

/** A picture as the provider handed it over. Held in memory only for as long as it takes to pass on. */
public record ReceivedPicture(byte[] bytes, String mimeType) {
}
