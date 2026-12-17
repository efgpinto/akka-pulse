package com.example.application;

import akka.javasdk.annotations.Component;
import akka.javasdk.annotations.Consume;
import akka.javasdk.annotations.Query;
import akka.javasdk.view.TableUpdater;
import akka.javasdk.view.View;
import com.example.domain.SyntheticRecordEvent;
import com.example.domain.SyntheticRecordEvent.RecordArchived;
import com.example.domain.SyntheticRecordEvent.RecordCreated;
import com.example.domain.SyntheticRecordEvent.RecordRestored;
import com.example.domain.SyntheticRecordEvent.RecordUpdated;

import java.util.List;

/** New view added by the canary build. It is built from the full journal in each region. */
@Component(id = "synthetic-record-status-view")
public class SyntheticRecordStatusView extends View {

  public record StatusEntry(String recordId, String status) {}
  public record StatusEntries(List<StatusEntry> entries) {}

  @Consume.FromEventSourcedEntity(SyntheticRecordEntity.class)
  public static class StatusUpdater extends TableUpdater<StatusEntry> {

    public Effect<StatusEntry> onEvent(SyntheticRecordEvent event) {
      var entityId = updateContext().eventSubject().orElse("");
      return switch (event) {
        case RecordCreated created -> effects().updateRow(new StatusEntry(entityId, "CREATED"));
        case RecordUpdated updated -> effects().updateRow(new StatusEntry(entityId, "UPDATED"));
        case RecordArchived archived -> effects().updateRow(new StatusEntry(entityId, "ARCHIVED"));
        case RecordRestored restored -> effects().updateRow(new StatusEntry(entityId, "RESTORED"));
      };
    }
  }

  public record StatusCount(long total) {}

  @Query("SELECT COUNT(*) AS total FROM synthetic_record_status WHERE status = :status")
  public QueryEffect<StatusCount> countByStatus(String status) {
    return queryResult();
  }
}
