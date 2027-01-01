package com.example.siteops.service;

/** Somebody else changed the task between reading it and writing it. */
public class TaskConflictException extends RuntimeException {
    public TaskConflictException(String message) {
        super(message);
    }
}
