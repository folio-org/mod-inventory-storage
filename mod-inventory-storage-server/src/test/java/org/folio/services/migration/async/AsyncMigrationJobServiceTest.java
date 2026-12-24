package org.folio.services.migration.async;

import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.CANCELLED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.COMPLETED_WITH_ERRORS;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.IDS_PUBLISHED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.ID_PUBLISHING_FAILED;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.IN_PROGRESS;
import static org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus.PENDING_CANCEL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.folio.rest.jaxrs.model.AsyncMigrationJob;
import org.folio.rest.jaxrs.model.AsyncMigrationJob.JobStatus;
import org.folio.rest.jaxrs.model.AsyncMigrationJobCounts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class AsyncMigrationJobServiceTest {

  private static final String MIGRATION = "instanceStatisticalCodes";

  @ParameterizedTest
  @EnumSource(value = JobStatus.class, names = {"IN_PROGRESS", "IDS_PUBLISHED"})
  void activeJobIsCompletedWhenAllRecordsAreProcessed(JobStatus status) {
    var job = job(status, 10, 10, 0);

    AsyncMigrationJobService.updateCompletion(job);

    assertEquals(COMPLETED, job.getJobStatus());
    assertNotNull(job.getFinishedDate());
  }

  @Test
  void activeJobIsCompletedWithErrorsWhenSomeRecordsFailed() {
    var job = job(IDS_PUBLISHED, 10, 8, 2);

    AsyncMigrationJobService.updateCompletion(job);

    assertEquals(COMPLETED_WITH_ERRORS, job.getJobStatus());
    assertNotNull(job.getFinishedDate());
  }

  @Test
  void activeJobIsNotCompletedWhileRecordsAreLeft() {
    var job = job(IN_PROGRESS, 10, 8, 1);

    AsyncMigrationJobService.updateCompletion(job);

    assertEquals(IN_PROGRESS, job.getJobStatus());
    assertNull(job.getFinishedDate());
  }

  @Test
  void activeJobWithoutTotalIsNotCompleted() {
    var job = job(IN_PROGRESS, 10, 10, 0);
    job.setTotal(new ArrayList<>());

    AsyncMigrationJobService.updateCompletion(job);

    assertEquals(IN_PROGRESS, job.getJobStatus());
  }

  @Test
  void completedJobGetsErrorsWhenFailedRecordsAreCountedAfterTheCompletion() {
    var finishedDate = new Date(1000);
    // records delivered again were counted, so the job was completed before its last records were processed
    var job = job(COMPLETED, 10, 12, 1).withFinishedDate(finishedDate);

    AsyncMigrationJobService.updateCompletion(job);

    assertEquals(COMPLETED_WITH_ERRORS, job.getJobStatus());
    assertEquals(finishedDate, job.getFinishedDate());
  }

  @Test
  void completedJobStaysCompletedWhenMoreRecordsAreProcessed() {
    var finishedDate = new Date(1000);
    var job = job(COMPLETED, 10, 13, 0).withFinishedDate(finishedDate);

    AsyncMigrationJobService.updateCompletion(job);

    assertEquals(COMPLETED, job.getJobStatus());
    assertEquals(finishedDate, job.getFinishedDate());
  }

  @ParameterizedTest
  @EnumSource(value = JobStatus.class, names = {"COMPLETED_WITH_ERRORS", "CANCELLED", "PENDING_CANCEL",
                                                "ID_PUBLISHING_FAILED"})
  void otherStatusesAreNotChanged(JobStatus status) {
    var job = job(status, 10, 10, 2);

    AsyncMigrationJobService.updateCompletion(job);

    assertEquals(status, job.getJobStatus());
    assertNull(job.getFinishedDate());
  }

  @ParameterizedTest
  @EnumSource(JobStatus.class)
  void onlyMessagesOfCancelledCancellingAndFailedJobsAreDropped(JobStatus status) {
    var expected = !List.of(CANCELLED, PENDING_CANCEL, ID_PUBLISHING_FAILED).contains(status);

    assertEquals(expected, AsyncMigrationRecordProcessor.shouldProcess(status));
  }

  @Test
  void messagesOfMissingJobAreDropped() {
    assertFalse(AsyncMigrationRecordProcessor.shouldProcess(null));
  }

  private static AsyncMigrationJob job(JobStatus status, int total, int processed, int failed) {
    return new AsyncMigrationJob()
      .withJobStatus(status)
      .withMigrations(List.of(MIGRATION))
      .withTotal(counts(total))
      .withProcessed(counts(processed))
      .withFailed(counts(failed));
  }

  private static List<AsyncMigrationJobCounts> counts(int count) {
    var counts = new ArrayList<AsyncMigrationJobCounts>();
    counts.add(new AsyncMigrationJobCounts().withMigrationName(MIGRATION).withCount(count));
    return counts;
  }
}
