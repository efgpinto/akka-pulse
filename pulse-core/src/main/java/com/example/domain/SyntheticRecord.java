package com.example.domain;

import java.time.Instant;

public record SyntheticRecord(
    String recordId,
    String name,
    String value,
    String status,
    int version,
    Instant lastUpdated,
    String note,
    String appliedBy) {

  public SyntheticRecord restored(Instant at) {
    return new SyntheticRecord(recordId, name, value, "RESTORED", version + 1, at, note, "v5");
  }


  public SyntheticRecord withValue(String newValue, Instant updatedAt, String note) {
    return new SyntheticRecord(recordId, name, newValue, "UPDATED", version + 1, updatedAt, note, "v5");
  }

  public SyntheticRecord archived(Instant at) {
    return new SyntheticRecord(recordId, name, value, "ARCHIVED", version + 1, at, note, "v5");
  }

  public static SyntheticRecord create(String recordId, String name, String value, Instant createdAt) {
    return new SyntheticRecord(recordId, name, value, "CREATED", 1, createdAt, null, "v5");
  }
}
