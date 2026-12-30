package es.rodrigonant.p2ai.xls2llm.portal.fileupload;

import es.rodrigonant.p2ai.xls2llm.document.DocumentManager;
import es.rodrigonant.p2ai.xls2llm.llmapi.LLMService;
import es.rodrigonant.p2ai.xls2llm.model.Input2xls;
import es.rodrigonant.p2ai.xls2llm.model.ProgressBar;
import es.rodrigonant.p2ai.xls2llm.model.Question;
import es.rodrigonant.p2ai.xls2llm.model.Request2LLM;
import es.rodrigonant.p2ai.xls2llm.model.classification.CategorizationResponse;
import es.rodrigonant.p2ai.xls2llm.model.classification.CommentRow;
import es.rodrigonant.p2ai.xls2llm.model.classification.CategoryCol;
import es.rodrigonant.p2ai.xls2llm.model.classification.ClassificationStatus;
import es.rodrigonant.p2ai.xls2llm.service.ProgressTracker;
import es.rodrigonant.p2ai.xls2llm.service.UploadBatchCheckpoint;
import es.rodrigonant.p2ai.xls2llm.service.UploadProgressState;
import es.rodrigonant.p2ai.xls2llm.validation.ClassificationValidator;
import es.rodrigonant.p2ai.xls2llm.validation.ProjectProfile;
import es.rodrigonant.p2ai.xls2llm.validation.ProjectProfileLoader;
import es.rodrigonant.p2ai.xls2llm.validation.ClassificationResponseReconciler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Controller
public class FileUploadController {

    private static final Logger LOG = LoggerFactory.getLogger(FileUploadController.class);

    @Autowired
    private DocumentManager dr;

    @Autowired
    @Qualifier("gpt-service")
    private LLMService llmService;

    @Autowired
    private ProgressTracker progressTracker;

    @Autowired
    private ClassificationValidator classificationValidator;

    @Autowired
    private ProjectProfileLoader profileLoader;

    @Autowired
    private ClassificationResponseReconciler responseReconciler;

    @Autowired
    private SecondPassClassifier secondPassClassifier;

    @GetMapping("/")
    public String index(Model model) {
        ProjectProfile profile = profileLoader.getProfile();
        model.addAttribute("profile", profile);
        model.addAttribute("profileTitle", profile.title() == null || profile.title().isBlank()
                ? profile.projectId() : profile.title());
        return "formUpload";
    }

    @PostMapping("/api/upload/{uploadId}/resume")
    public ResponseEntity<?> resumeUpload(@org.springframework.web.bind.annotation.PathVariable Long uploadId)
            throws IOException {
        return handleFileUpload(null, uploadId, null, null, null);
    }

    @GetMapping("/api/upload/{uploadId}/download")
    public ResponseEntity<?> downloadSavedUpload(@org.springframework.web.bind.annotation.PathVariable Long uploadId)
            throws IOException {
        UploadProgressState state = progressTracker.getState(uploadId);
        if (state == null || state.outputPath() == null || !new File(state.outputPath()).isFile()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Saved spreadsheet not found."));
        }
        File result = new File(state.outputPath());
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + result.getName())
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .contentLength(result.length())
                .body(new InputStreamResource(new FileInputStream(result)));
    }
    
    private static final int batchSize = 10;
    @org.springframework.beans.factory.annotation.Value("${xls2llm.classification.concurrency:4}")
    private int classificationConcurrency;
    
    @PostMapping("/upload")
    public ResponseEntity<?> handleFileUpload(@RequestParam(value = "file", required = false) MultipartFile file, @RequestParam(value = "uploadId", required = false) Long uploadId, @RequestParam(value = "startLine", required = false) Integer startLine, @RequestParam(value = "rowLimit", required = false) Integer rowLimit, Model model) throws IOException {
	    boolean resuming = file == null;
    	boolean idWasNull = (uploadId == null);
      if (uploadId == null) {
            uploadId = (long) (Math.random() * 100000000);
      }
        Instant executionStartedAt = Instant.now();
        LOG.info("=== UPLOAD START === uploadId=" + uploadId + " (provided=" + !idWasNull + "), resume=" + resuming + ", startLine=" + startLine + ", rowLimit=" + rowLimit);
        UploadSession session = prepareUpload(file, uploadId, startLine, rowLimit, resuming);
        if (session.errorResponse() != null) return session.errorResponse();
        String inputPath = session.inputPath();
        String outputPath = session.outputPath();
        Integer effectiveStart = session.effectiveStart();
        Integer effectiveLimit = session.effectiveLimit();
        boolean restartWholeJob = session.restartWholeJob();
        startLine = session.progressStartLine();

        // Process file (reuse logic from CommandLineRunnerV1)
        // If rowLimit is null or not positive, pass null to process all rows
//        Request2LLM req = dr.getDocument(inputPath, effectiveLimit);
        List<Request2LLM> reqs = dr.getDocument(inputPath, effectiveStart, effectiveLimit, batchSize);
        ProgressBar progress = resuming ? progressTracker.getProgress(uploadId)
                : progressTracker.createJob(uploadId, getRequestSize(reqs, null), inputPath, outputPath,
                        effectiveStart, effectiveLimit);
        if (resuming) {
            if (restartWholeJob) progress.restartFromBeginning(effectiveStart);
            else progress.resume();
            progressTracker.persist(uploadId);
            if (restartWholeJob) progressTracker.consumeRestartRequired(uploadId);
        }
        int previouslyCompleted = resuming && !restartWholeJob ? progress.getCurrState() : 0;
        
        // rowOffset is 0-based index from start of data. When passed to Input2xls,
        // it will be converted to Excel row by adding CONTENT_INITIAL_LINE in setContentIntoXls.
        // startLine is 1-based user input, so convert: startLine=15 -> index=14
        int rowOffset = (effectiveStart != null && effectiveStart > 0) ? effectiveStart - 1 : 0;
        int currentRowOffset = rowOffset;
        
        // for every 10 rows: call LLM and write output
//        List<Question> qsts = req.question().split(batchSize);
        RestoredBatches restored = restoreCompletedBatches(reqs, resuming, restartWholeJob, uploadId);
        Question allCommentsQuestion = restored.question();
        Map<Long, CommentRow> allFirstPassComments = restored.comments();
        Map<Long, ClassificationStatus> allValidationStatuses = restored.statuses();
        Map<Long, String> allValidationReasons = restored.reasons();
        int validatedRows = restored.validatedRows();
        int successfulRows = restored.successfulRows();
        int missingResultRows = restored.missingRows();
        int unexpectedResultIds = restored.unexpectedIds();
        int duplicateResultIds = restored.duplicateIds();
        int secondPassItems = 0;
        int secondPassCorrectedN = 0;
        int secondPassResolvedR = 0;
        boolean llmUnavailable = false;
        String interruptionError = null;
        long promptDurationNanos = 0L;
        int promptCount = 0;
        ExecutorService initialPassExecutor = Executors.newFixedThreadPool(
                Math.min(classificationConcurrency, Math.max(1, reqs.size())));
        AtomicInteger initialPromptCount = new AtomicInteger();
        AtomicLong initialPromptDurationNanos = new AtomicLong();
        List<Future<List<CategorizationResponse>>> initialPassCalls = new ArrayList<>();
        for (Request2LLM req : reqs) {
            initialPassCalls.add(initialPassExecutor.submit(() -> {
                long started = System.nanoTime();
                initialPromptCount.incrementAndGet();
                try {
                    return llmService.promptCategorization(req);
                } finally {
                    initialPromptDurationNanos.addAndGet(System.nanoTime() - started);
                }
            }));
        }
        try {
        for (int requestIndex = 0; requestIndex < reqs.size(); requestIndex++) {
            Request2LLM req = reqs.get(requestIndex);
            List<CategorizationResponse> responses;
            int completedBeforeBatch = currentRowOffset - rowOffset;
            if (!llmUnavailable) {
                try {
                    responses = initialPassCalls.get(requestIndex).get();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for initial classification", ex);
                } catch (ExecutionException ex) {
                    llmUnavailable = true;
                    Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                    interruptionError = cause.getMessage() == null
                            ? cause.getClass().getSimpleName() : cause.getMessage();
                    responses = List.of();
                    LOG.error("LLM failed for uploadId=" + uploadId + "; stopping after this batch: "
                            + interruptionError, cause);
                }
            } else {
                responses = List.of();
            }
            BatchClassification batch = classifyBatch(req, responses, uploadId);
            ClassificationResponseReconciler.Result reconciliation = batch.reconciliation();
            Map<Long, CommentRow> firstPassComments = batch.comments();
            Map<Long, ClassificationStatus> validationStatuses = batch.statuses();
            Map<Long, String> validationReasons = batch.reasons();
            Map<Long, List<ClassificationValidator.Issue>> validationIssues = batch.issues();
            unexpectedResultIds += reconciliation.unexpectedIds().size();
            duplicateResultIds += reconciliation.duplicateIds().size();
            validatedRows += batch.validatedRows();
            successfulRows += batch.successfulRows();

            if (allCommentsQuestion == null) {
                allCommentsQuestion = new Question(req.question().getRowZeroUserQuestion());
                allCommentsQuestion.setRowZeroSystemQuestions(new ArrayList<>(req.question().getRowZeroSystemQuestions()));
            }
            for (int i = 0; i < req.question().getCommentIds().size(); i++) {
                allCommentsQuestion.addNextLine(req.question().getCommentIds().get(i), req.question().getNextLines().get(i));
            }
            allFirstPassComments.putAll(firstPassComments);
            allValidationStatuses.putAll(validationStatuses);
            allValidationReasons.putAll(validationReasons);

            missingResultRows += batch.missingRows();
            List<CategorizationResponse> finalResponses = responseFromComments(firstPassComments);
            // Diagnostic logging: responses and processed counts
            int responsesCount = finalResponses.size();
            int commentsCount = 0;
            if (finalResponses != null) {
                for (CategorizationResponse cr : finalResponses) {
                    if (cr.getComments() != null) commentsCount += cr.getComments().size();
                }
            }
            LOG.info("Batch starting at rowOffset=" + currentRowOffset + ": responses.count=" + responsesCount + ", comments.count=" + commentsCount);
            Input2xls input = Input2xls.fromCategorizationResponseList(finalResponses, currentRowOffset);
            validationIssues.forEach((commentId, issues) -> issues.stream()
                    .forEach(issue -> {
                        if (issue.columnIndex() >= 0) {
                            input.markInvalid(Math.toIntExact(commentId), issue.columnIndex());
                        } else {
                            for (int column = 0; column < classificationValidator.variableCount(); column++) {
                                input.markInvalid(Math.toIntExact(commentId), column);
                            }
                        }
                    }));
            for (Long commentId : req.question().getCommentIds()) {
                ClassificationStatus status = validationStatuses.get(commentId);
                if (status != null) input.markValidationStatus(Math.toIntExact(commentId),
                        classificationValidator.variableCount(), status, validationReasons.get(commentId));
                if (!firstPassComments.containsKey(commentId)) {
                    for (int column = 0; column < classificationValidator.variableCount(); column++) {
                        input.markInvalid(Math.toIntExact(commentId), column);
                    }
                }
            }
            // Log Input2xls entries
            Enumeration<Integer> rowsDbg = input.getRowIndexes();
            StringBuilder sb = new StringBuilder();
            int processed = 0;
            while (rowsDbg.hasMoreElements()) {
                int rr = rowsDbg.nextElement();
                Enumeration<Integer> colsDbg = input.getColIndexes(rr);
                boolean rowHasCol = false;
                while (colsDbg.hasMoreElements()) {
                    int cc = colsDbg.nextElement();
                    sb.append("[r=").append(rr).append(",c=").append(cc).append(",v=").append(input.getCellContent(rr, cc)).append("] ");
                    rowHasCol = true;
                }
                if (rowHasCol) processed++;
            }
            LOG.info("Prepared Input2xls entries: " + sb.toString());
            // Use the original input file only for the first write; subsequent writes must use the last output
            String sourcePath = ((!resuming || restartWholeJob) && currentRowOffset == rowOffset && processed > 0)
                    || (resuming && !new File(outputPath).exists()) ? inputPath : outputPath;
            try {
                dr.writeDocument(sourcePath, outputPath, input);
            } catch (RuntimeException writeFailure) {
                progress.interrupt("Falha ao salvar o lote iniciado na linha "
                        + (effectiveStart == null ? completedBeforeBatch + 1 : effectiveStart + completedBeforeBatch)
                        + ": " + writeFailure.getMessage());
                progressTracker.persist(uploadId);
                throw writeFailure;
            }
            // Advance the offset by the actual number of comment rows written (use input rows count)
            currentRowOffset += processed;
            int completedRows = currentRowOffset - rowOffset;
            int checkpointRows = previouslyCompleted + (llmUnavailable ? completedBeforeBatch : completedRows);
            boolean advancesDurableCheckpoint = !llmUnavailable && checkpointRows > progress.getCurrState();
            if (advancesDurableCheckpoint) {
                int checkpointNumber = progressTracker.getState(uploadId).completedBatches() + 1;
                progressTracker.writeBatchCheckpoint(uploadId, new UploadBatchCheckpoint(checkpointNumber,
                        new ArrayList<>(req.question().getCommentIds()),
                        new ArrayList<>(req.question().getNextLines()), firstPassComments,
                        validationStatuses, validationReasons, reconciliation.unexpectedIds().size(),
                        reconciliation.duplicateIds().size(), reconciliation.missingIds().size()));
            }
            progress.setCheckpoint(checkpointRows,
                    checkpointRows == 0 ? 0 : (startLine == null ? checkpointRows : startLine + checkpointRows - 1),
                    startLine == null ? checkpointRows + 1 : startLine + checkpointRows);
            if (advancesDurableCheckpoint) progressTracker.commitBatchCheckpoint(uploadId);
            else progressTracker.persist(uploadId);
            LOG.info("Progress: " + (currentRowOffset - rowOffset) + ", Current row offset: " + currentRowOffset);
            if (llmUnavailable) break;
        }
        } finally {
            initialPassExecutor.shutdownNow();
            promptCount += initialPromptCount.get();
            promptDurationNanos += initialPromptDurationNanos.get();
        }

        SecondPassOutcome secondPass = runSecondPass(!llmUnavailable, allCommentsQuestion,
                allFirstPassComments, allValidationStatuses, allValidationReasons,
                uploadId, progress, rowOffset, inputPath, outputPath);
        if (secondPass != null) {
            secondPassItems = secondPass.attempted();
            secondPassCorrectedN = secondPass.correctedN();
            secondPassResolvedR = secondPass.resolvedR();
            promptCount += secondPass.promptCount();
            promptDurationNanos += secondPass.promptDurationNanos();
            successfulRows = secondPass.successfulRows();
        }

        ProjectProfile profile = profileLoader.getProfile();
        String validationSuccessRate = validatedRows == 0 ? "N/A"
                : String.format(java.util.Locale.ROOT, "%.2f%%", successfulRows * 100.0 / validatedRows);
        Map<String, String> executionMetadata = new java.util.LinkedHashMap<>();
        executionMetadata.put("Profile", profile.projectId() + "@" + profile.version());
        executionMetadata.put("Profile ID", profile.projectId());
        executionMetadata.put("Profile version", profile.version());
        executionMetadata.put("Model", llmService.getModelName());
        executionMetadata.put("Rows processed", String.valueOf(validatedRows));
        executionMetadata.put("Rows passed validation", String.valueOf(successfulRows));
        executionMetadata.put("Remaining errors/reviews", String.valueOf(Math.max(0, validatedRows - successfulRows)));
        executionMetadata.put("Rows missing LLM result", String.valueOf(missingResultRows));
        long totalExecutionMillis = java.time.Duration.between(executionStartedAt, Instant.now()).toMillis();
        executionMetadata.put("Total execution time", String.format(java.util.Locale.ROOT,
                "%.2f seconds", totalExecutionMillis / 1000.0));
        executionMetadata.put("Average time per AI prompt/batch", promptCount == 0 ? "N/A"
                : String.format(java.util.Locale.ROOT, "%.2f seconds",
                        promptDurationNanos / (double) promptCount / 1_000_000_000.0));
        executionMetadata.put("Second-pass items", String.valueOf(secondPassItems));
        executionMetadata.put("Second-pass max retakes", String.valueOf(secondPassClassifier.maxRetakes()));
        executionMetadata.put("Final retake status rule",
                "VALID only when the final retake passes validation; otherwise INVALID");
        executionMetadata.put("Second-pass N corrected", String.valueOf(secondPassCorrectedN));
        executionMetadata.put("Second-pass R resolved by agreement", String.valueOf(secondPassResolvedR));
        executionMetadata.put("Unexpected LLM result IDs", String.valueOf(unexpectedResultIds));
        executionMetadata.put("Duplicate LLM result IDs", String.valueOf(duplicateResultIds));
        executionMetadata.put("Validation success rate", validationSuccessRate);
        executionMetadata.put("Execution ID", String.valueOf(uploadId));
        executionMetadata.put("Started at (UTC)", executionStartedAt.toString());
        try {
            dr.writeExecutionMetadata(inputPath, outputPath, executionMetadata);
        } catch (RuntimeException writeFailure) {
            progress.interrupt("Falha ao salvar os metadados finais. Os lotes anteriores permanecem no arquivo parcial: "
                    + writeFailure.getMessage());
            throw writeFailure;
        }

        if (interruptionError != null) {
            int nextLine = progress.getNextLine();
            progress.interrupt("Falha ao processar o lote iniciado na linha " + nextLine + ": "
                    + interruptionError + ". O arquivo parcial foi baixado; retome usando essa linha como início.");
            progressTracker.persist(uploadId);
        } else {
            progress.complete();
            progressTracker.persist(uploadId);
            progressTracker.deleteCompletedJobsExcept(uploadId);
        }
        
        // Return the written file as a download
        File result = new File(outputPath);
        InputStreamResource resource = new InputStreamResource(new FileInputStream(result));
        
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + result.getName())
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .contentLength(result.length())
                .body(resource);
    }
    
    
    private BatchClassification classifyBatch(Request2LLM request,
            List<CategorizationResponse> responses, Long uploadId) {
        ClassificationResponseReconciler.Result reconciliation = responseReconciler
                .reconcile(request.question(), responses);
        if (!reconciliation.missingIds().isEmpty() || !reconciliation.duplicateIds().isEmpty()
                || !reconciliation.unexpectedIds().isEmpty()) {
            LOG.info("LLM response reconciliation for uploadId=" + uploadId + ": missing="
                    + reconciliation.missingIds() + ", duplicate=" + reconciliation.duplicateIds()
                    + ", unexpected=" + reconciliation.unexpectedIds());
        }

        Map<Long, CommentRow> comments = commentsById(reconciliation.responses());
        Map<Long, ClassificationStatus> statuses = new HashMap<>();
        Map<Long, String> reasons = new HashMap<>();
        Map<Long, List<ClassificationValidator.Issue>> issues = new HashMap<>();
        int successfulRows = 0;
        int missingRows = 0;
        for (Long commentId : request.question().getCommentIds()) {
            CommentRow comment = comments.get(commentId);
            ClassificationStatus status;
            if (comment == null) {
                status = ClassificationStatus.INVALID;
                reasons.put(commentId, "The first pass returned no result for this comment.");
                issues.put(commentId, List.of(new ClassificationValidator.Issue(
                        "", "No result after the single second pass", -1)));
                missingRows++;
            } else {
                ClassificationValidator.ValidationResult validation = classificationValidator.validate(comment);
                boolean duplicate = reconciliation.duplicateIds().contains(commentId);
                status = validation.hasHardErrors() || duplicate ? ClassificationStatus.INVALID
                        : validation.requiresReview() ? ClassificationStatus.REVIEW : ClassificationStatus.VALID;
                String reason = validation.hasHardErrors()
                        ? ClassificationValidator.summarizeIssues(validation.issues()) : "";
                if (duplicate) reason = appendReason(reason, "Duplicate result for commentId=" + commentId);
                if (validation.requiresReview()) {
                    reason = appendReason(reason,
                            "Review: " + ClassificationValidator.summarizeIssues(validation.reviewReasons()));
                }
                if (!reason.isBlank()) reasons.put(commentId, reason);
                if (status == ClassificationStatus.INVALID) issues.put(commentId, validation.issues());
                for (CategoryCol category : comment.getCategories()) {
                    if (category.getEvaluationType() == null) continue;
                    String variable = classificationValidator.variableName(category.getEvaluationType());
                    if (variable != null) category.setCode(
                            classificationValidator.serializeCode(variable, category.getCode()));
                }
            }
            statuses.put(commentId, status);
            if (status == ClassificationStatus.VALID) successfulRows++;
            if (status == ClassificationStatus.INVALID || status == ClassificationStatus.REVIEW) {
                LOG.warn("Validation result uploadId=" + uploadId + ", commentId=" + commentId
                        + ", status=" + status + ", reason=" + reasons.get(commentId));
            }
        }
        return new BatchClassification(reconciliation, comments, statuses, reasons, issues,
                request.question().getCommentIds().size(), successfulRows, missingRows);
    }

    private record BatchClassification(ClassificationResponseReconciler.Result reconciliation,
            Map<Long, CommentRow> comments, Map<Long, ClassificationStatus> statuses,
            Map<Long, String> reasons, Map<Long, List<ClassificationValidator.Issue>> issues,
            int validatedRows, int successfulRows, int missingRows) {}

    private RestoredBatches restoreCompletedBatches(List<Request2LLM> requests, boolean resuming,
            boolean restartWholeJob, Long uploadId) {
        Map<Long, CommentRow> comments = new LinkedHashMap<>();
        Map<Long, ClassificationStatus> statuses = new LinkedHashMap<>();
        Map<Long, String> reasons = new LinkedHashMap<>();
        if (!resuming || restartWholeJob || requests.isEmpty()) {
            return new RestoredBatches(null, comments, statuses, reasons, 0, 0, 0, 0, 0);
        }

        Question template = requests.get(0).question();
        Question restoredQuestion = new Question(template.getRowZeroUserQuestion());
        restoredQuestion.setRowZeroSystemQuestions(new ArrayList<>(template.getRowZeroSystemQuestions()));
        int validatedRows = 0;
        int successfulRows = 0;
        int missingRows = 0;
        int unexpectedIds = 0;
        int duplicateIds = 0;
        for (UploadBatchCheckpoint checkpoint : progressTracker.readBatchCheckpoints(uploadId)) {
            for (int i = 0; i < checkpoint.commentIds().size(); i++) {
                restoredQuestion.addNextLine(checkpoint.commentIds().get(i), checkpoint.texts().get(i));
            }
            comments.putAll(checkpoint.comments());
            statuses.putAll(checkpoint.statuses());
            reasons.putAll(checkpoint.reasons());
            validatedRows += checkpoint.commentIds().size();
            successfulRows += (int) checkpoint.statuses().values().stream()
                    .filter(status -> status == ClassificationStatus.VALID).count();
            missingRows += checkpoint.missingIds();
            unexpectedIds += checkpoint.unexpectedIds();
            duplicateIds += checkpoint.duplicateIds();
        }
        return new RestoredBatches(restoredQuestion, comments, statuses, reasons,
                validatedRows, successfulRows, missingRows, unexpectedIds, duplicateIds);
    }

    private record RestoredBatches(Question question, Map<Long, CommentRow> comments,
            Map<Long, ClassificationStatus> statuses, Map<Long, String> reasons,
            int validatedRows, int successfulRows, int missingRows, int unexpectedIds, int duplicateIds) {}

    private UploadSession prepareUpload(MultipartFile file, Long uploadId, Integer startLine,
            Integer rowLimit, boolean resuming) throws IOException {
        if (resuming) return prepareResumedUpload(uploadId);
        if (file == null || file.isEmpty()) {
            return UploadSession.error(ResponseEntity.badRequest().body(Map.of("message", "An Excel file is required.")));
        }
        Path jobDirectory = progressTracker.createJobDirectory(uploadId);
        File inputFile = jobDirectory.resolve("input.xlsx").toFile();
        file.transferTo(inputFile);
        Integer effectiveStart = startLine != null && startLine > 0 ? startLine : null;
        Integer effectiveLimit = rowLimit != null && rowLimit > 0 ? rowLimit : null;
        return new UploadSession(inputFile.getAbsolutePath(), jobDirectory.resolve("output.xlsx").toString(),
                effectiveStart, effectiveLimit, false, startLine, null);
    }

    private SecondPassOutcome runSecondPass(boolean firstPassSucceeded, Question allCommentsQuestion,
            Map<Long, CommentRow> firstPassComments, Map<Long, ClassificationStatus> statuses,
            Map<Long, String> reasons, Long uploadId, ProgressBar progress, int rowOffset,
            String inputPath, String outputPath) {
        if (!firstPassSucceeded || allCommentsQuestion == null
                || statuses.values().stream().noneMatch(ClassificationStatus::requiresSecondPass)) return null;

        SecondPassClassifier.Result result = secondPassClassifier.run(allCommentsQuestion,
                firstPassComments, statuses, reasons,
                count -> { progress.addSecondPassTotal(count); progressTracker.persist(uploadId); },
                count -> { progress.completeSecondPassItems(count); progressTracker.persist(uploadId); });
        writeSecondPassResults(allCommentsQuestion, result, rowOffset, inputPath, outputPath);
        int successfulRows = (int) result.finalStatuses().values().stream()
                .filter(status -> status == ClassificationStatus.VALID).count();
        return new SecondPassOutcome(result.attempted(), result.correctedN(), result.resolvedR(),
                result.promptCount(), result.promptDurationNanos(), successfulRows);
    }

    private void writeSecondPassResults(Question question, SecondPassClassifier.Result result,
            int rowOffset, String inputPath, String outputPath) {
        List<CategorizationResponse> finalResponses = responseFromComments(result.finalComments());
        Input2xls output = Input2xls.fromCategorizationResponseList(finalResponses, rowOffset);
        for (Long commentId : question.getCommentIds()) {
            ClassificationStatus status = result.finalStatuses().get(commentId);
            if (status == null) continue;
            int row = Math.toIntExact(commentId);
            output.markValidationStatus(row, classificationValidator.variableCount(), status,
                    result.finalReasons().get(commentId));
            if (status != ClassificationStatus.INVALID) continue;
            markInvalidSecondPassRow(output, row, result.finalComments().get(commentId));
        }
        // Rebuild from the uploaded workbook to discard obsolete first-pass error styles.
        dr.writeDocument(inputPath, outputPath, output);
    }

    private void markInvalidSecondPassRow(Input2xls output, int row, CommentRow comment) {
        if (comment == null) {
            for (int column = 0; column < classificationValidator.variableCount(); column++) {
                output.markInvalid(row, column);
            }
            return;
        }
        ClassificationValidator.ValidationResult validation = classificationValidator.validate(comment);
        for (ClassificationValidator.Issue issue : validation.issues()) {
            if (issue.columnIndex() >= 0) output.markInvalid(row, issue.columnIndex());
        }
    }

    private record SecondPassOutcome(int attempted, int correctedN, int resolvedR,
            int promptCount, long promptDurationNanos, int successfulRows) {}

    private UploadSession prepareResumedUpload(Long uploadId) {
        UploadProgressState state = progressTracker.getState(uploadId);
        if (state == null || "COMPLETED".equals(state.status())) {
            return UploadSession.error(ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "No resumable upload found.")));
        }
        if (!"INTERRUPTED".equals(state.status())) {
            return UploadSession.error(ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "This upload is not interrupted.")));
        }
        if (!new File(state.inputPath()).isFile()) {
            return UploadSession.error(ResponseEntity.status(HttpStatus.GONE)
                    .body(Map.of("message", "The saved input file is missing.")));
        }
        boolean restartWholeJob = state.restartRequired() || state.current() >= state.total();
        Integer effectiveStart = restartWholeJob
                ? (state.requestedStartLine() == null ? 1 : state.requestedStartLine())
                : Math.max(1, state.nextLine());
        Integer effectiveLimit = restartWholeJob ? state.rowLimit()
                : remainingLimit(state.rowLimit(), state.current());
        return new UploadSession(state.inputPath(), state.outputPath(), effectiveStart,
                effectiveLimit, restartWholeJob, state.requestedStartLine(), null);
    }

    private Integer remainingLimit(Integer rowLimit, int completedRows) {
        if (rowLimit == null) return null;
        int remaining = rowLimit - completedRows;
        return remaining > 0 ? remaining : null;
    }

    private record UploadSession(String inputPath, String outputPath, Integer effectiveStart,
            Integer effectiveLimit, boolean restartWholeJob, Integer progressStartLine,
            ResponseEntity<?> errorResponse) {
        private static UploadSession error(ResponseEntity<?> response) {
            return new UploadSession(null, null, null, null, false, null, response);
        }
    }

    public int getRequestSize(List<Request2LLM> reqs, Integer limit) {
		int size = 0;
		for (Request2LLM r : reqs) {
			size += r.question().getNextLines().size();
		}
		// DocumentManager already applied the limit, so just return actual size
		return size;
	}

    private Map<Long, CommentRow> commentsById(List<CategorizationResponse> responses) {
        Map<Long, CommentRow> comments = new LinkedHashMap<>();
        if (responses == null) return comments;
        for (CategorizationResponse response : responses) {
            if (response == null || response.getComments() == null) continue;
            for (CommentRow comment : response.getComments()) {
                if (comment != null) comments.putIfAbsent(comment.getCommentId(), comment);
            }
        }
        return comments;
    }

    private List<CategorizationResponse> responseFromComments(Map<Long, CommentRow> comments) {
        CategorizationResponse response = new CategorizationResponse();
        response.setComments(new ArrayList<>(comments.values()));
        return List.of(response);
    }

    private String appendReason(String current, String addition) {
        if (current == null || current.isBlank()) return addition;
        if (addition == null || addition.isBlank()) return current;
        return current + "; " + addition;
    }

}
