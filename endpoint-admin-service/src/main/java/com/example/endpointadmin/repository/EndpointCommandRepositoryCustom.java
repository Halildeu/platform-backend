package com.example.endpointadmin.repository;

import com.example.endpointadmin.model.EndpointCommand;

import java.time.Instant;
import java.util.List;

public interface EndpointCommandRepositoryCustom {

    List<EndpointCommand> claimDeliverableBatch(String workerId, Instant now, Instant lockedUntil, int batchSize);

    /**
     * platform-backend#1206 — lock exactly this command row (no join, so no
     * other table is locked) and reload its committed state, inside the
     * caller's transaction.
     */
    void lockAndRefresh(EndpointCommand command);
}
