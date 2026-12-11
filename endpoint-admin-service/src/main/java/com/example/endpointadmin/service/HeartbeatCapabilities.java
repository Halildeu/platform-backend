package com.example.endpointadmin.service;

import com.example.endpointadmin.model.CommandType;

import java.util.List;

/**
 * The one rule for "this heartbeat advertises a capability", shared by the
 * heartbeat path ({@link EndpointHeartbeatService}) and the initial-inventory
 * sweeper so both decide eligibility the same way (Cross-AI design review D2):
 * the stored capabilities must be a list and one element must equal the
 * capability name ignoring case (locale-independent, unlike SQL upper()).
 */
final class HeartbeatCapabilities {

    private HeartbeatCapabilities() {
    }

    static boolean advertises(Object capabilities, CommandType capability) {
        if (!(capabilities instanceof List<?> list)) {
            return false;
        }
        for (Object item : list) {
            if (item != null && capability.name().equalsIgnoreCase(String.valueOf(item))) {
                return true;
            }
        }
        return false;
    }
}
