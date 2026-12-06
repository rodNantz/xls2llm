package es.rodrigonant.p2ai.xls2llm.service;

import java.time.Instant;

/** Durable progress metadata for spreadsheet uploads and CLI runs. */
public record UploadProgressState(
        long uploadId,
        int current,
        int total,
        int completedBatches,
        int lastCompletedLine,
        int nextLine,
        int secondPassCurrent,
        int secondPassTotal,
        String status,
        String error,
        String inputPath,
        String outputPath,
        Integer requestedStartLine,
        Integer rowLimit,
        boolean restartRequired,
        Boolean resumable,
        String updatedAt) {

    public static UploadProgressState running(long uploadId, int total, String inputPath,
            String outputPath, Integer requestedStartLine, Integer rowLimit) {
        return new UploadProgressState(uploadId, 0, total, 0, 0,
                requestedStartLine == null ? 1 : requestedStartLine,
                0, 0, "RUNNING", null, inputPath, outputPath,
                requestedStartLine, rowLimit, false, true, Instant.now().toString());
    }

    public static UploadProgressState runningCli(long uploadId, int total, String inputPath,
            String outputPath, Integer requestedStartLine, Integer rowLimit) {
        return new UploadProgressState(uploadId, 0, total, 0, 0,
                requestedStartLine == null ? 1 : requestedStartLine,
                0, 0, "RUNNING", null, inputPath, outputPath,
                requestedStartLine, rowLimit, false, false, Instant.now().toString());
    }

    public UploadProgressState withProgress(int current, int lastCompletedLine, int nextLine,
            int secondPassCurrent, int secondPassTotal, String status, String error) {
        return new UploadProgressState(uploadId, current, total, completedBatches, lastCompletedLine, nextLine,
                secondPassCurrent, secondPassTotal, status, error, inputPath, outputPath,
                requestedStartLine, rowLimit, restartRequired, resumable, Instant.now().toString());
    }

    public UploadProgressState interruptedAfterRestart() {
        if (current >= total && supportsResume()) {
            return restartFromBeginning(
                    "A execução foi interrompida após a primeira passada; retome para refazer o trabalho e concluir a validação.");
        }
        return withProgress(current, lastCompletedLine, nextLine, secondPassCurrent,
                secondPassTotal, "INTERRUPTED", "O processo foi reiniciado; retome a partir do checkpoint salvo.");
    }

    public UploadProgressState restartFromBeginning(String reason) {
        int firstLine = requestedStartLine == null ? 1 : requestedStartLine;
        return new UploadProgressState(uploadId, 0, total, 0, 0, firstLine, 0, 0,
                "INTERRUPTED", reason, inputPath, outputPath, requestedStartLine,
                rowLimit, true, resumable, Instant.now().toString());
    }

    public UploadProgressState consumeRestartRequired() {
        return new UploadProgressState(uploadId, current, total, completedBatches, lastCompletedLine, nextLine,
                secondPassCurrent, secondPassTotal, status, error, inputPath, outputPath,
                requestedStartLine, rowLimit, false, resumable, Instant.now().toString());
    }

    public UploadProgressState withCompletedBatches(int count) {
        return new UploadProgressState(uploadId, current, total, count, lastCompletedLine, nextLine,
                secondPassCurrent, secondPassTotal, status, error, inputPath, outputPath,
                requestedStartLine, rowLimit, restartRequired, resumable, Instant.now().toString());
    }

    public boolean supportsResume() {
        // Progress files written before this flag existed belong to resumable portal jobs.
        return resumable == null || resumable;
    }
}
