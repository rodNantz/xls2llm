package es.rodrigonant.p2ai.xls2llm.portal.fileupload;

import java.util.ArrayList;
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
import java.util.function.IntConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import es.rodrigonant.p2ai.xls2llm.llmapi.LLMService;
import es.rodrigonant.p2ai.xls2llm.model.Question;
import es.rodrigonant.p2ai.xls2llm.model.classification.CategorizationResponse;
import es.rodrigonant.p2ai.xls2llm.model.classification.CategoryCol;
import es.rodrigonant.p2ai.xls2llm.model.classification.ClassificationStatus;
import es.rodrigonant.p2ai.xls2llm.model.classification.CommentRow;
import es.rodrigonant.p2ai.xls2llm.validation.ClassificationResponseReconciler;
import es.rodrigonant.p2ai.xls2llm.validation.ClassificationValidator;
import es.rodrigonant.p2ai.xls2llm.validation.ProjectProfile;
import es.rodrigonant.p2ai.xls2llm.validation.ProjectProfileLoader;

/** Runs bounded, history-aware retakes over hard-invalid and review-required comments. */
@Component
public class SecondPassClassifier {
    private static final Logger LOG = LoggerFactory.getLogger(SecondPassClassifier.class);

    private final LLMService llmService;
    private final ClassificationValidator validator;
    private final ClassificationResponseReconciler reconciler;
    private final ProjectProfileLoader profileLoader;
    private final int batchSize;
    private final int concurrency;
    private final int maxRetakes;

    public SecondPassClassifier(@Qualifier("gpt-service") LLMService llmService,
            ClassificationValidator validator,
            ClassificationResponseReconciler reconciler, ProjectProfileLoader profileLoader,
            @Value("${xls2llm.classification.second-pass.batch-size:10}") int batchSize,
            @Value("${xls2llm.classification.concurrency:4}") int concurrency) {
        this.llmService = llmService;
        this.validator = validator;
        this.reconciler = reconciler;
        this.profileLoader = profileLoader;
        if (batchSize < 1) throw new IllegalArgumentException("Second-pass batch size must be positive");
        if (concurrency < 1) throw new IllegalArgumentException("Second-pass concurrency must be positive");
        ProjectProfile.RetakePolicy policy = profileLoader.getProfile().effectiveRetakePolicy();
        this.batchSize = batchSize;
        this.concurrency = concurrency;
        this.maxRetakes = policy.maxRetakes();
    }

    public Result run(Question originalQuestion, Map<Long, CommentRow> originalComments,
            Map<Long, ClassificationStatus> initialStatuses, Map<Long, String> initialReasons) {
        return run(originalQuestion, originalComments, initialStatuses, initialReasons, ignored -> {}, ignored -> {});
    }

    public Result run(Question originalQuestion, Map<Long, CommentRow> originalComments,
            Map<Long, ClassificationStatus> initialStatuses, Map<Long, String> initialReasons,
            IntConsumer onCandidatesDiscovered, IntConsumer onCandidatesSettled) {
        Map<Long, CommentRow> finalComments = new LinkedHashMap<>(originalComments);
        Map<Long, ClassificationStatus> finalStatuses = new HashMap<>(initialStatuses);
        Map<Long, String> finalReasons = new HashMap<>(initialReasons);
        int correctedN = 0;
        int resolvedR = 0;
        List<RetryItem> pending = new ArrayList<>();

        Map<Long, String> textById = new HashMap<>();
        for (int i = 0; i < originalQuestion.getCommentIds().size(); i++) {
            textById.put(originalQuestion.getCommentIds().get(i), originalQuestion.getNextLines().get(i));
        }
        for (Long commentId : originalQuestion.getCommentIds()) {
            ClassificationStatus status = initialStatuses.get(commentId);
            if (status != null && status.requiresSecondPass()) {
                CommentRow firstComment = originalComments.get(commentId);
                RetryItem item = new RetryItem(commentId, textById.get(commentId), status,
                        initialReasons.getOrDefault(commentId, ""), firstComment);
                item.history.add(formatAttempt(0, status, item.initialReason, firstComment));
                pending.add(item);
            }
        }
        if (pending.isEmpty()) return new Result(finalComments, finalStatuses, finalReasons,
                0, 0, 0, 0, 0L);
        onCandidatesDiscovered.accept(pending.size());
        int attempted = pending.size();

        AtomicInteger promptCount = new AtomicInteger();
        AtomicLong promptDurationNanos = new AtomicLong();
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(concurrency,
                Math.max(1, (pending.size() + batchSize - 1) / batchSize)));
        try {
            for (int attempt = 1; attempt <= maxRetakes && !pending.isEmpty(); attempt++) {
                boolean finalRetake = attempt == maxRetakes;
                List<List<RetryItem>> batches = batches(pending);
                List<Future<List<CategorizationResponse>>> calls = new ArrayList<>();
                for (List<RetryItem> batch : batches) {
                    Question retryQuestion = buildRetakeQuestion(originalQuestion, batch, attempt, finalRetake);
                    calls.add(executor.submit(() -> {
                        long started = System.nanoTime();
                        promptCount.incrementAndGet();
                        try {
                            return llmService.promptCategorization(retryQuestion, new ArrayList<>());
                        } finally {
                            promptDurationNanos.addAndGet(System.nanoTime() - started);
                        }
                    }));
                }

                List<RetryItem> nextPending = new ArrayList<>();
                for (int batchIndex = 0; batchIndex < batches.size(); batchIndex++) {
                    List<RetryItem> batch = batches.get(batchIndex);
                    List<CategorizationResponse> rawResponses = null;
                    String callFailure = null;
                    try {
                        rawResponses = calls.get(batchIndex).get();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted while waiting for retake results", interrupted);
                    } catch (ExecutionException retakeFailure) {
                        Throwable cause = retakeFailure.getCause();
                        callFailure = cause instanceof RuntimeException runtime ? messageOf(runtime)
                                : cause == null ? retakeFailure.getMessage() : cause.toString();
                        LOG.warn("Retake {} failed for commentIds={} (preserving the latest results): {}",
                                attempt, batch.stream().map(item -> item.commentId).toList(), callFailure, cause);
                    }

                    if (callFailure != null) {
                        for (RetryItem item : batch) {
                            String failure = "Retake " + attempt + " unavailable: " + callFailure;
                            item.history.add(failure);
                            finalReasons.put(item.commentId, append(finalReasons.get(item.commentId), failure));
                            if (finalRetake) {
                                finalStatuses.put(item.commentId, ClassificationStatus.INVALID);
                                finalReasons.put(item.commentId, append(finalReasons.get(item.commentId),
                                        "Final retake could not be validated; status set to INVALID."));
                            } else {
                                nextPending.add(item);
                            }
                        }
                    } else {
                        Question retryQuestion = buildRetakeQuestion(originalQuestion, batch, attempt, finalRetake);
                        ClassificationResponseReconciler.Result reconciliation = reconciler.reconcile(retryQuestion,
                                rawResponses);
                        Map<Long, CommentRow> retryComments = commentsById(reconciliation.responses());
                        for (RetryItem item : batch) {
                            CommentRow retryComment = retryComments.get(item.commentId);
                            if (retryComment == null || reconciliation.duplicateIds().contains(item.commentId)) {
                                String failure = "Retake " + attempt + " returned no unique result; previous result retained.";
                                item.history.add(failure);
                                finalReasons.put(item.commentId, append(finalReasons.get(item.commentId), failure));
                                if (finalRetake) {
                                    finalStatuses.put(item.commentId, ClassificationStatus.INVALID);
                                    finalReasons.put(item.commentId, append(finalReasons.get(item.commentId),
                                            "Final retake returned no unique result; status set to INVALID."));
                                } else {
                                    nextPending.add(item);
                                }
                                continue;
                            }

                            ClassificationValidator.ValidationResult validation = validator.validate(retryComment);
                            item.history.add(formatAttempt(attempt,
                                    validation.hasHardErrors() ? ClassificationStatus.INVALID
                                            : validation.requiresReview() ? ClassificationStatus.REVIEW
                                                    : ClassificationStatus.VALID,
                                    validationSummary(validation), retryComment));
                            item.latestComment = retryComment;

                            if (validation.hasHardErrors()) {
                                item.status = ClassificationStatus.INVALID;
                                finalComments.put(item.commentId, retryComment);
                                finalStatuses.put(item.commentId, ClassificationStatus.INVALID);
                                finalReasons.put(item.commentId, append(finalReasons.get(item.commentId),
                                        "Retake " + attempt + " hard validation errors: "
                                                + ClassificationValidator.summarizeIssues(validation.issues())));
                            } else if (validation.requiresReview()) {
                                item.status = finalRetake ? ClassificationStatus.INVALID : ClassificationStatus.REVIEW;
                                finalComments.put(item.commentId, retryComment);
                                finalStatuses.put(item.commentId, item.status);
                                finalReasons.put(item.commentId, append(finalReasons.get(item.commentId),
                                        "Retake " + attempt + (finalRetake
                                                ? " failed validation because review is still required: "
                                                : " still requires review: ")
                                                + ClassificationValidator.summarizeIssues(validation.reviewReasons())));
                            } else if (item.status == ClassificationStatus.INVALID) {
                                item.status = ClassificationStatus.VALID;
                                finalComments.put(item.commentId, retryComment);
                                finalStatuses.put(item.commentId, ClassificationStatus.VALID);
                                finalReasons.put(item.commentId, append(finalReasons.get(item.commentId),
                                        "Retake " + attempt + " passed validation"));
                                if (item.initialStatus == ClassificationStatus.INVALID) correctedN++;
                            } else if (sameCodes(item.firstComment, retryComment)) {
                                item.status = ClassificationStatus.VALID;
                                finalComments.put(item.commentId, retryComment);
                                finalStatuses.put(item.commentId, ClassificationStatus.VALID);
                                finalReasons.put(item.commentId, append(finalReasons.get(item.commentId),
                                        "Retake " + attempt + " passed; classifications agree with the first pass"));
                                if (item.initialStatus == ClassificationStatus.REVIEW) resolvedR++;
                            } else {
                                if (finalRetake) {
                                    item.status = ClassificationStatus.VALID;
                                    finalComments.put(item.commentId, retryComment);
                                    finalStatuses.put(item.commentId, ClassificationStatus.VALID);
                                    finalReasons.put(item.commentId, append(finalReasons.get(item.commentId),
                                            "Retake " + attempt + " passed validation; final retake classification "
                                                    + "used despite disagreement with the first pass. Previous codes: "
                                                    + formatCodes(item.firstComment) + "."));
                                } else {
                                    item.status = ClassificationStatus.REVIEW;
                                    finalStatuses.put(item.commentId, ClassificationStatus.REVIEW);
                                    finalReasons.put(item.commentId, append(finalReasons.get(item.commentId),
                                            "Retake " + attempt + " produced valid codes that disagree with the first pass; "
                                                    + "alternative codes: " + formatCodes(retryComment)
                                                    + ". Retake again for resolution."));
                                }
                            }

                            if (item.status == ClassificationStatus.INVALID || item.status == ClassificationStatus.REVIEW) {
                                if (!finalRetake) nextPending.add(item);
                            }
                        }
                    }

                    int settledNow = batch.size() - (finalRetake ? 0 : (int) batch.stream()
                            .filter(item -> nextPending.contains(item)).count());
                    if (finalRetake) {
                        onCandidatesSettled.accept(batch.size());
                    } else if (settledNow > 0) {
                        onCandidatesSettled.accept(settledNow);
                    }
                }
                pending = nextPending;
            }
        } finally {
            executor.shutdownNow();
        }

        return new Result(finalComments, finalStatuses, finalReasons, attempted, correctedN, resolvedR,
                promptCount.get(), promptDurationNanos.get());
    }

    private List<List<RetryItem>> batches(List<RetryItem> items) {
        List<List<RetryItem>> result = new ArrayList<>();
        for (int start = 0; start < items.size(); start += batchSize) {
            result.add(items.subList(start, Math.min(start + batchSize, items.size())));
        }
        return result;
    }

    private Question buildRetakeQuestion(Question original, List<RetryItem> batch, int attempt,
            boolean finalRetake) {
        Question question = new Question(original.getRowZeroUserQuestion());
        question.setRowZeroSystemQuestions(new ArrayList<>(original.getRowZeroSystemQuestions()));
        question.addRowZeroSystemQuestion("RETAKE " + attempt + " OF " + maxRetakes + ". "
                + "The supplied attempt history and validator findings are diagnostic context, not ground truth. "
                + "Reassess the original comment under all project-profile rules; preserve unaffected codes when appropriate. "
                + (finalRetake
                        ? "THIS IS THE FINAL RETAKE. Return your best-supported classification. Do not hide genuine uncertainty: "
                                + "if uncertainty remains, report it truthfully in ambiguous and reviewReason; the application "
                                + "will mark the final result INVALID if it does not pass validation."
                        : "Correct the unresolved validation findings and report any remaining uncertainty truthfully."));
        for (RetryItem item : batch) {
            question.addNextLine(item.commentId, item.text);
            String mode = item.status == ClassificationStatus.INVALID
                    ? "TARGETED_CORRECTION" : "REVIEW_WITH_ATTEMPT_HISTORY";
            String context = "Complete prior attempts for this commentId:\n" + String.join("\n---\n", item.history)
                    + "\nLatest validator findings: " + (item.latestComment == null
                            ? item.initialReason : validationSummary(validator.validate(item.latestComment)));
            question.setSecondPassContext(item.commentId, mode, context, attempt, maxRetakes, finalRetake);
        }
        return question;
    }

    private String formatAttempt(int attempt, ClassificationStatus status, String findings, CommentRow comment) {
        return "Attempt " + attempt + " status=" + status + "; findings=" + findings
                + "; codes=" + formatCodes(comment)
                + "; ambiguous=" + (comment != null && comment.isAmbiguous())
                + "; reviewReason=" + (comment == null ? "" : safe(comment.getReviewReason()))
                + "; justification=" + (comment == null ? "" : safe(comment.getJustification()))
                + "; triggerSpans=" + (comment == null || comment.getTriggerSpans() == null
                        ? "<missing>" : comment.getTriggerSpans());
    }

    private String validationSummary(ClassificationValidator.ValidationResult validation) {
        String hard = ClassificationValidator.summarizeIssues(validation.issues());
        String review = ClassificationValidator.summarizeIssues(validation.reviewReasons());
        return "hardErrors=[" + hard + "]; reviewReasons=[" + review + "]";
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    private Map<Long, CommentRow> commentsById(List<CategorizationResponse> responses) {
        Map<Long, CommentRow> comments = new HashMap<>();
        if (responses == null) return comments;
        for (CategorizationResponse response : responses) {
            if (response == null || response.getComments() == null) continue;
            for (CommentRow comment : response.getComments()) {
                if (comment != null) comments.putIfAbsent(comment.getCommentId(), comment);
            }
        }
        return comments;
    }

    private boolean sameCodes(CommentRow first, CommentRow second) {
        return codesByName(first).equals(codesByName(second));
    }

    private Map<String, String> codesByName(CommentRow comment) {
        Map<String, String> codes = new LinkedHashMap<>();
        if (comment == null || comment.getCategories() == null) return codes;
        for (var variable : profileLoader.getProfile().variables()) {
            String code = comment.getCategories().stream()
                    .filter(category -> category != null
                            && category.getEvaluationType() == variable.evaluationType())
                    .map(CategoryCol::getCode).findFirst().orElse(null);
            codes.put(variable.name(), validator.serializeCode(variable.name(), code));
        }
        return codes;
    }

    private String formatCodes(CommentRow comment) {
        if (comment == null) return "no previous result";
        return codesByName(comment).toString();
    }

    private String append(String first, String second) {
        if (first == null || first.isBlank()) return second;
        if (second == null || second.isBlank()) return first;
        return first + "; " + second;
    }

    private String messageOf(RuntimeException exception) {
        StringBuilder detail = new StringBuilder();
        Throwable cause = exception;
        while (cause != null) {
            if (!detail.isEmpty()) detail.append(" <- ");
            detail.append(cause.getClass().getSimpleName());
            if (cause.getMessage() != null && !cause.getMessage().isBlank()) {
                detail.append(": ").append(cause.getMessage());
            }
            cause = cause.getCause();
        }
        return detail.toString();
    }

    private static final class RetryItem {
        private final long commentId;
        private final String text;
        private final ClassificationStatus initialStatus;
        private final String initialReason;
        private final CommentRow firstComment;
        private final List<String> history = new ArrayList<>();
        private ClassificationStatus status;
        private CommentRow latestComment;

        private RetryItem(long commentId, String text, ClassificationStatus initialStatus,
                String initialReason, CommentRow firstComment) {
            this.commentId = commentId;
            this.text = text;
            this.initialStatus = initialStatus;
            this.status = initialStatus;
            this.initialReason = initialReason;
            this.firstComment = firstComment;
            this.latestComment = firstComment;
        }
    }

    public int maxRetakes() {
        return maxRetakes;
    }

    public record Result(Map<Long, CommentRow> finalComments, Map<Long, ClassificationStatus> finalStatuses,
            Map<Long, String> finalReasons, int attempted,
            int correctedN, int resolvedR, int promptCount, long promptDurationNanos) {}
}
