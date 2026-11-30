package es.rodrigonant.p2ai.xls2llm.service;

import java.time.Instant;

/** Durable checkpoint metadata for a resumable spreadsheet upload. */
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
        String updatedAt) {

    public static UploadProgressState running(long uploadId, int total, String inputPath,
            String outputPath, Integer requestedStartLine, Integer rowLimit) {
        return new UploadProgressState(uploadId, 0, total, 0, 0,
                requestedStartLine == null ? 1 : requestedStartLine,
                0, 0, "RUNNING", null, inputPath, outputPath,
                requestedStartLine, rowLimit, false, Instant.now().toString());
    }

    public UploadProgressState withProgress(int current, int lastCompletedLine, int nextLine,
            int secondPassCurrent, int secondPassTotal, String status, String error) {
        return new UploadProgressState(uploadId, current, total, completedBatches, lastCompletedLine, nextLine,
                secondPassCurrent, secondPassTotal, status, error, inputPath, outputPath,
                requestedStartLine, rowLimit, restartRequired, Instant.now().toString());
    }

    public UploadProgressState interruptedAfterRestart() {
        if (current >= total) {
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
                rowLimit, true, Instant.now().toString());
    }

    public UploadProgressState consumeRestartRequired() {
        return new UploadProgressState(uploadId, current, total, completedBatches, lastCompletedLine, nextLine,
                secondPassCurrent, secondPassTotal, status, error, inputPath, outputPath,
                requestedStartLine, rowLimit, false, Instant.now().toString());
    }

    public UploadProgressState withCompletedBatches(int count) {
        return new UploadProgressState(uploadId, current, total, count, lastCompletedLine, nextLine,
                secondPassCurrent, secondPassTotal, status, error, inputPath, outputPath,
                requestedStartLine, rowLimit, restartRequired, Instant.now().toString());
    }
}
