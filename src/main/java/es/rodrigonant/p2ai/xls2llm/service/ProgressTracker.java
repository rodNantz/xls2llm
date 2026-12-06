package es.rodrigonant.p2ai.xls2llm.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import es.rodrigonant.p2ai.xls2llm.model.ProgressBar;

@Service
public class ProgressTracker {
    private static final Logger LOG = LoggerFactory.getLogger(ProgressTracker.class);
    private final ConcurrentHashMap<Long, ProgressBar> progressMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, UploadProgressState> states = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;
    private final Path jobsDirectory;

    @Autowired
    public ProgressTracker(ObjectMapper objectMapper,
            @Value("${xls2llm.jobs.directory:./data/jobs}") String jobsDirectory) {
        this.objectMapper = objectMapper;
        this.jobsDirectory = Path.of(jobsDirectory).toAbsolutePath().normalize();
        restoreSavedProgress();
    }

    /** Convenience constructor for existing unit tests that need only in-memory progress. */
    public ProgressTracker() {
        this(new ObjectMapper(), "./target/test-jobs");
    }

    public ProgressBar createProgress(Long uploadId, int total) {
        ProgressBar progress = new ProgressBar(total);
        progressMap.put(uploadId, progress);
        return progress;
    }

    public synchronized ProgressBar createJob(Long uploadId, int total, String inputPath,
            String outputPath, Integer startLine, Integer rowLimit) {
        return createJob(uploadId, total, inputPath, outputPath, startLine, rowLimit, true);
    }

    public synchronized ProgressBar createCliJob(Long uploadId, int total, String inputPath,
            String outputPath, Integer startLine, Integer rowLimit) {
        return createJob(uploadId, total, inputPath, outputPath, startLine, rowLimit, false);
    }

    private synchronized ProgressBar createJob(Long uploadId, int total, String inputPath,
            String outputPath, Integer startLine, Integer rowLimit, boolean resumable) {
        if (states.containsKey(uploadId)) {
            throw new IllegalArgumentException("An upload with this ID already exists: " + uploadId);
        }
        ProgressBar progress = new ProgressBar(total);
        progressMap.put(uploadId, progress);
        UploadProgressState state = resumable
                ? UploadProgressState.running(uploadId, total, inputPath, outputPath, startLine, rowLimit)
                : UploadProgressState.runningCli(uploadId, total, inputPath, outputPath, startLine, rowLimit);
        states.put(uploadId, state);
        writeState(state);
        return progress;
    }

    public ProgressBar getProgress(Long uploadId) {
        return progressMap.get(uploadId);
    }

    public UploadProgressState getState(Long uploadId) {
        return states.get(uploadId);
    }

    public Path getProgressFilePath(Long uploadId) {
        return progressFile(uploadId);
    }

    public Path createJobDirectory(Long uploadId) {
        try {
            Path directory = jobsDirectory.resolve(uploadId.toString()).normalize();
            if (!directory.startsWith(jobsDirectory)) throw new IllegalArgumentException("Invalid upload ID");
            Files.createDirectories(jobsDirectory);
            Files.createDirectory(directory);
            return directory;
        } catch (IOException e) {
            throw new IllegalStateException("Unable to create upload job directory for " + uploadId, e);
        }
    }

    public synchronized void persist(Long uploadId) {
        ProgressBar progress = progressMap.get(uploadId);
        UploadProgressState state = states.get(uploadId);
        if (progress == null || state == null) return;
        UploadProgressState updated = state.withProgress(progress.getCurrState(),
                progress.getLastCompletedLine(), progress.getNextLine(), progress.getSecondPassCurrent(),
                progress.getSecondPassTotal(), progress.getStatus(), progress.getError());
        states.put(uploadId, updated);
        writeState(updated);
    }

    public synchronized void consumeRestartRequired(Long uploadId) {
        UploadProgressState state = states.get(uploadId);
        if (state != null && state.restartRequired()) {
            states.put(uploadId, state.consumeRestartRequired());
            persist(uploadId);
        }
    }

    public synchronized void writeBatchCheckpoint(Long uploadId, UploadBatchCheckpoint checkpoint) {
        UploadProgressState state = states.get(uploadId);
        if (state == null) throw new IllegalArgumentException("No durable job found for " + uploadId);
        int expectedNumber = state.completedBatches() + 1;
        if (checkpoint.batchNumber() != expectedNumber) {
            throw new IllegalArgumentException("Expected checkpoint batch " + expectedNumber
                    + ", got " + checkpoint.batchNumber());
        }
        Path destination = checkpointDirectory(state)
                .resolve(String.format("batch-%06d.json", expectedNumber));
        writeJsonAtomically(checkpoint, destination);
    }

    public synchronized void commitBatchCheckpoint(Long uploadId) {
        ProgressBar progress = progressMap.get(uploadId);
        UploadProgressState state = states.get(uploadId);
        if (progress == null || state == null) throw new IllegalArgumentException("No progress found for " + uploadId);
        UploadProgressState updated = state.withProgress(progress.getCurrState(),
                progress.getLastCompletedLine(), progress.getNextLine(), progress.getSecondPassCurrent(),
                progress.getSecondPassTotal(), progress.getStatus(), progress.getError())
                .withCompletedBatches(state.completedBatches() + 1);
        states.put(uploadId, updated);
        writeState(updated);
    }

    public java.util.List<UploadBatchCheckpoint> readBatchCheckpoints(Long uploadId) {
        UploadProgressState state = states.get(uploadId);
        if (state == null || state.completedBatches() == 0) return java.util.List.of();
        java.util.List<UploadBatchCheckpoint> checkpoints = new java.util.ArrayList<>();
        try {
            Path directory = checkpointDirectory(state);
            for (int batch = 1; batch <= state.completedBatches(); batch++) {
                Path file = directory.resolve(String.format("batch-%06d.json", batch));
                checkpoints.add(objectMapper.readValue(file.toFile(), UploadBatchCheckpoint.class));
            }
            return java.util.List.copyOf(checkpoints);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read completed batch checkpoints for " + uploadId, e);
        }
    }

    public void updateProgress(Long uploadId, int state) {
        ProgressBar progress = progressMap.get(uploadId);
        if (progress == null) throw new IllegalArgumentException("Progress not found for uploadId: " + uploadId);
        progress.setState(state);
        persist(uploadId);
    }

    public void removeProgress(Long uploadId) {
        progressMap.remove(uploadId);
    }

    public synchronized void deleteCompletedJobsExcept(Long uploadIdToKeep) {
        for (UploadProgressState state : states.values()) {
            if ((uploadIdToKeep != null && state.uploadId() == uploadIdToKeep)
                    || !"COMPLETED".equals(state.status())) continue;
            Path jobDirectory = progressFile(state.uploadId()).getParent();
            try (var paths = Files.walk(jobDirectory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
                states.remove(state.uploadId());
                progressMap.remove(state.uploadId());
            } catch (IOException e) {
                LOG.warn("Unable to delete completed upload files for {}", state.uploadId(), e);
            }
        }
    }

    private void restoreSavedProgress() {
        try {
            Files.createDirectories(jobsDirectory);
            try (var directories = Files.newDirectoryStream(jobsDirectory)) {
                for (Path directory : directories) {
                    if (!Files.isDirectory(directory)) continue;
                    Path file = directory.resolve("progress.json");
                    if (!Files.isRegularFile(file)) continue;
                    try {
                        UploadProgressState state = objectMapper.readValue(file.toFile(), UploadProgressState.class);
                        if (state.inputPath() == null || state.outputPath() == null
                                || !Files.exists(Path.of(state.inputPath()))) {
                            state = state.withProgress(state.current(), state.lastCompletedLine(), state.nextLine(),
                                    state.secondPassCurrent(), state.secondPassTotal(), "INTERRUPTED",
                                    "Arquivo de entrada do checkpoint não foi encontrado.");
                        } else if (state.current() > 0 && !Files.exists(Path.of(state.outputPath()))) {
                            state = state.restartFromBeginning(
                                    "Planilha de checkpoint ausente; a execução será retomada do início.");
                        } else if (state.current() > 0 && state.supportsResume() && !hasAllBatchCheckpoints(state)) {
                            state = state.restartFromBeginning(
                                    "Dados de um lote concluído estão ausentes; a execução será refeita do início.");
                        } else if ("RUNNING".equals(state.status())) {
                            state = state.interruptedAfterRestart();
                        }
                        states.put(state.uploadId(), state);
                        progressMap.put(state.uploadId(), ProgressBar.restore(state.total(), state.current(),
                                state.lastCompletedLine(), state.nextLine(), state.secondPassCurrent(),
                                state.secondPassTotal(), state.status(), state.error()));
                        writeState(state);
                    } catch (Exception corruptedState) {
                        LOG.error("Ignoring unreadable progress checkpoint {}", file, corruptedState);
                        try {
                            Files.move(file, file.resolveSibling(file.getFileName() + ".corrupt"),
                                    StandardCopyOption.REPLACE_EXISTING);
                        } catch (IOException quarantineFailure) {
                            LOG.error("Unable to quarantine corrupt progress checkpoint {}", file, quarantineFailure);
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Unable to restore saved upload progress from " + jobsDirectory, e);
        }
    }

    private void writeState(UploadProgressState state) {
        writeJsonAtomically(state, progressFile(state.uploadId()));
    }

    private void writeJsonAtomically(Object value, Path destination) {
        try {
            Files.createDirectories(destination.getParent());
            Path temporary = Files.createTempFile(destination.getParent(), destination.getFileName() + ".", ".tmp");
            try {
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), value);
                try {
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException atomicMoveUnsupported) {
                    Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Unable to persist upload checkpoint " + destination, e);
        }
    }

    private Path checkpointDirectory(UploadProgressState state) {
        Path directory = jobsDirectory.resolve(Long.toString(state.uploadId())).resolve("checkpoints").normalize();
        if (!directory.startsWith(jobsDirectory)) throw new IllegalStateException("Invalid checkpoint directory");
        return directory;
    }

    private boolean hasAllBatchCheckpoints(UploadProgressState state) {
        if (state.completedBatches() <= 0) return false;
        try {
            Path directory = checkpointDirectory(state);
            for (int batch = 1; batch <= state.completedBatches(); batch++) {
                Path file = directory.resolve(String.format("batch-%06d.json", batch));
                objectMapper.readValue(file.toFile(), UploadBatchCheckpoint.class);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            LOG.warn("Unable to validate batch checkpoints for upload {}", state.uploadId(), e);
            return false;
        }
    }

    private Path progressFile(Long uploadId) {
        return jobsDirectory.resolve(uploadId.toString()).resolve("progress.json");
    }
}
