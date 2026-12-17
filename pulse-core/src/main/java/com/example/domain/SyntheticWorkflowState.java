package com.example.domain;

public record SyntheticWorkflowState(
    String workflowId,
    String input,
    String status,
    String failureReason,
    int delaySeconds,
    String auditNote) {

  public SyntheticWorkflowState audited(String note) {
    return new SyntheticWorkflowState(workflowId, input, "COMPLETED", failureReason, delaySeconds, note);
  }

  public static SyntheticWorkflowState start(String workflowId, String input, int delaySeconds) {
    return new SyntheticWorkflowState(workflowId, input, "STARTED", "", delaySeconds, null);
  }

  public SyntheticWorkflowState withStatus(String newStatus) {
    return new SyntheticWorkflowState(workflowId, input, newStatus, failureReason, delaySeconds, auditNote);
  }

  public SyntheticWorkflowState withFailure(String reason) {
    return new SyntheticWorkflowState(workflowId, input, "COMPENSATED", reason, delaySeconds, auditNote);
  }
}
