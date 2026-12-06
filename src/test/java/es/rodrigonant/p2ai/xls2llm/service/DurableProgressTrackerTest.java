package es.rodrigonant.p2ai.xls2llm.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;

import es.rodrigonant.p2ai.xls2llm.model.classification.ClassificationStatus;

class DurableProgressTrackerTest {
    @TempDir
    Path jobsDirectory;

    @Test
    void atomicallyPersistsCheckpointAndRestoresInterruptedJobAfterRestart() throws Exception {
        Path jobDirectory = Files.createDirectory(jobsDirectory.resolve("101"));
        Path input = Files.writeString(jobDirectory.resolve("input.xlsx"), "fixture input");
        Path output = jobDirectory.resolve("output.xlsx");
        Files.writeString(output, "fixture output");
        ProgressTracker tracker = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());
        var progress = tracker.createJob(101L, 40, input.toString(), output.toString(), 5, 40);

        tracker.writeBatchCheckpoint(101L, new UploadBatchCheckpoint(1, List.of(5L),
                List.of("comment"), Map.of(), Map.of(5L, ClassificationStatus.VALID), Map.of(), 0, 0, 0));
        progress.setCheckpoint(20, 24, 25);
        tracker.commitBatchCheckpoint(101L);

        Path manifest = jobsDirectory.resolve("101").resolve("progress.json");
        UploadProgressState written = new ObjectMapper().readValue(manifest.toFile(), UploadProgressState.class);
        assertEquals(20, written.current());
        assertEquals(1, written.completedBatches());
        assertEquals(24, written.lastCompletedLine());
        assertEquals(25, written.nextLine());
        try (var paths = Files.list(jobsDirectory)) {
            assertTrue(paths.noneMatch(path -> path.toString().endsWith(".tmp")));
        }

        ProgressTracker restarted = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());
        assertEquals("INTERRUPTED", restarted.getProgress(101L).getStatus());
        assertEquals(20, restarted.getProgress(101L).getCurrState());
        assertEquals(24, restarted.getProgress(101L).getLastCompletedLine());
        assertEquals(25, restarted.getProgress(101L).getNextLine());
        assertTrue(restarted.getProgress(101L).getError().contains("reiniciado"));
        assertEquals(input.toString(), restarted.getState(101L).inputPath());
        assertEquals(1, restarted.readBatchCheckpoints(101L).size());
        assertEquals(ClassificationStatus.VALID,
                restarted.readBatchCheckpoints(101L).get(0).statuses().get(5L));
    }

    @Test
    void restartsFromBeginningWhenRestartHappensAfterAllFirstPassBatches() throws Exception {
        Path jobDirectory = Files.createDirectory(jobsDirectory.resolve("121"));
        Path input = Files.writeString(jobDirectory.resolve("input.xlsx"), "fixture input");
        Path output = Files.writeString(jobDirectory.resolve("output.xlsx"), "fixture output");
        ProgressTracker tracker = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());
        var progress = tracker.createJob(121L, 10, input.toString(), output.toString(), 3, null);
        tracker.writeBatchCheckpoint(121L, new UploadBatchCheckpoint(1, List.of(3L), List.of("text"),
                Map.of(), Map.of(3L, ClassificationStatus.VALID), Map.of(), 0, 0, 0));
        progress.setCheckpoint(10, 12, 13);
        progress.addSecondPassTotal(1);
        progress.completeSecondPassItems(1);
        tracker.commitBatchCheckpoint(121L);

        ProgressTracker restarted = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());

        assertEquals("INTERRUPTED", restarted.getProgress(121L).getStatus());
        assertEquals(0, restarted.getProgress(121L).getCurrState());
        assertEquals(3, restarted.getProgress(121L).getNextLine());
        assertEquals(0, restarted.getProgress(121L).getSecondPassCurrent());
        assertTrue(restarted.getState(121L).restartRequired());
    }

    @Test
    void restartsFromBeginningWhenACommittedBatchPayloadIsMissing() throws Exception {
        Path jobDirectory = Files.createDirectory(jobsDirectory.resolve("111"));
        Path input = Files.writeString(jobDirectory.resolve("input.xlsx"), "fixture input");
        Path output = Files.writeString(jobDirectory.resolve("output.xlsx"), "fixture output");
        ProgressTracker tracker = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());
        var progress = tracker.createJob(111L, 40, input.toString(), output.toString(), null, null);
        tracker.writeBatchCheckpoint(111L, new UploadBatchCheckpoint(1, List.of(1L), List.of("text"),
                Map.of(), Map.of(1L, ClassificationStatus.VALID), Map.of(), 0, 0, 0));
        progress.setCheckpoint(10, 10, 11);
        tracker.commitBatchCheckpoint(111L);
        Files.delete(jobDirectory.resolve("checkpoints").resolve("batch-000001.json"));

        ProgressTracker restarted = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());

        assertEquals(0, restarted.getProgress(111L).getCurrState());
        assertTrue(restarted.getState(111L).restartRequired());
    }

    @Test
    void resetsCheckpointToStartIfOutputWorkbookWasLost() throws Exception {
        Path input = Files.writeString(jobsDirectory.resolve("source.xlsx"), "fixture input");
        ProgressTracker tracker = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());
        var progress = tracker.createJob(202L, 30, input.toString(),
                jobsDirectory.resolve("missing-output.xlsx").toString(), 7, null);
        progress.setCheckpoint(10, 16, 17);
        tracker.persist(202L);

        ProgressTracker restarted = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());

        assertEquals("INTERRUPTED", restarted.getProgress(202L).getStatus());
        assertEquals(0, restarted.getProgress(202L).getCurrState());
        assertEquals(0, restarted.getProgress(202L).getLastCompletedLine());
        assertEquals(7, restarted.getProgress(202L).getNextLine());
        assertTrue(restarted.getProgress(202L).getError().contains("retomada do início"));
    }

    @Test
    void preservesCliProgressAfterRestartWithoutTreatingItAsResumable() throws Exception {
        Path input = Files.writeString(jobsDirectory.resolve("cli-input.xlsx"), "fixture input");
        Path output = Files.writeString(jobsDirectory.resolve("cli-output.xlsx"), "fixture output");
        ProgressTracker tracker = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());
        var progress = tracker.createCliJob(212L, 30, input.toString(), output.toString(), 5, 30);
        progress.setCheckpoint(20, 24, 25);
        tracker.persist(212L);

        Path manifest = tracker.getProgressFilePath(212L);
        UploadProgressState saved = new ObjectMapper().readValue(manifest.toFile(), UploadProgressState.class);
        assertFalse(saved.supportsResume());

        ProgressTracker restarted = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());

        assertEquals("INTERRUPTED", restarted.getProgress(212L).getStatus());
        assertEquals(20, restarted.getProgress(212L).getCurrState());
        assertEquals(24, restarted.getProgress(212L).getLastCompletedLine());
        assertEquals(25, restarted.getProgress(212L).getNextLine());
        assertFalse(restarted.getState(212L).restartRequired());
    }

    @Test
    void quarantinesCorruptManifestWithoutBlockingOtherRecoverableJobs() throws Exception {
        Path input = Files.writeString(jobsDirectory.resolve("source.xlsx"), "fixture input");
        ProgressTracker tracker = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());
        tracker.createJob(303L, 10, input.toString(), jobsDirectory.resolve("output.xlsx").toString(), null, null);
        Path corruptDirectory = Files.createDirectory(jobsDirectory.resolve("404"));
        Path corrupt = Files.writeString(corruptDirectory.resolve("progress.json"), "{not-json");

        ProgressTracker restarted = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());

        assertNotNull(restarted.getProgress(303L));
        assertEquals("INTERRUPTED", restarted.getProgress(303L).getStatus());
        assertFalse(Files.exists(corrupt));
        assertTrue(Files.exists(corruptDirectory.resolve("progress.json.corrupt")));
    }

    @Test
    void refusesToReuseAnExistingUploadId() throws Exception {
        Path input = Files.writeString(jobsDirectory.resolve("source.xlsx"), "fixture input");
        ProgressTracker tracker = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());
        tracker.createJob(505L, 10, input.toString(), jobsDirectory.resolve("output.xlsx").toString(), null, null);

        assertThrows(IllegalArgumentException.class, () -> tracker.createJob(505L, 10,
                input.toString(), jobsDirectory.resolve("other.xlsx").toString(), null, null));
    }

    @Test
    void deletesOlderCompletedJobsButKeepsLatestAndInterruptedJobs() throws Exception {
        Path input = Files.writeString(jobsDirectory.resolve("source.xlsx"), "fixture input");
        ProgressTracker tracker = new ProgressTracker(new ObjectMapper(), jobsDirectory.toString());
        var olderCompleted = tracker.createJob(601L, 1, input.toString(),
                jobsDirectory.resolve("601/output.xlsx").toString(), null, null);
        olderCompleted.complete();
        tracker.persist(601L);
        var latestCompleted = tracker.createJob(602L, 1, input.toString(),
                jobsDirectory.resolve("602/output.xlsx").toString(), null, null);
        latestCompleted.complete();
        tracker.persist(602L);
        var interrupted = tracker.createJob(603L, 1, input.toString(),
                jobsDirectory.resolve("603/output.xlsx").toString(), null, null);
        interrupted.interrupt("fixture interruption");
        tracker.persist(603L);

        tracker.deleteCompletedJobsExcept(602L);

        assertFalse(Files.exists(jobsDirectory.resolve("601")));
        assertTrue(Files.exists(jobsDirectory.resolve("602/progress.json")));
        assertTrue(Files.exists(jobsDirectory.resolve("603/progress.json")));
        assertEquals("COMPLETED", tracker.getState(602L).status());
        assertEquals("INTERRUPTED", tracker.getState(603L).status());
        assertEquals(null, tracker.getState(601L));
    }
}
