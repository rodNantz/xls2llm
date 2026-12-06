package es.rodrigonant.p2ai.xls2llm.service;

import java.util.List;
import java.util.Map;

import es.rodrigonant.p2ai.xls2llm.model.classification.ClassificationStatus;
import es.rodrigonant.p2ai.xls2llm.model.classification.CommentRow;

/** First-pass data needed to resume validation and the independent second pass. */
public record UploadBatchCheckpoint(
        int batchNumber,
        List<Long> commentIds,
        List<String> texts,
        Map<Long, CommentRow> comments,
        Map<Long, ClassificationStatus> statuses,
        Map<Long, String> reasons,
        int unexpectedIds,
        int duplicateIds,
        int missingIds) {}
