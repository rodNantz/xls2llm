package es.rodrigonant.p2ai.xls2llm.validation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonAlias;

import es.rodrigonant.p2ai.xls2llm.model.classification.CategoryType;
import es.rodrigonant.p2ai.xls2llm.model.classification.ClassificationStatus;

public record ProjectProfile(
        String projectId,
        String version,
        String model,
        String title,
        String description,
        String source,
        String instructions,
        List<Variable> variables,
        List<String> notApplicableAliases,
        Map<String, String> notApplicableOutput,
        @JsonAlias("dependencies") List<Dependency> hardRules,
        List<String> instructionSections,
        RetakePolicy retakePolicy) {

    public String promptInstructions() {
        List<String> sections = new ArrayList<>();
        if (instructions != null && !instructions.isBlank()) sections.add(instructions);
        if (instructionSections != null) sections.addAll(instructionSections);
        return String.join("\n", sections);
    }

    public RetakePolicy effectiveRetakePolicy() {
        return retakePolicy == null ? RetakePolicy.DEFAULT : retakePolicy.withDefaults();
    }

    public record RetakePolicy(Integer maxRetakes, ClassificationStatus finalUnresolvedReviewStatus) {
        private static final RetakePolicy DEFAULT = new RetakePolicy(1, ClassificationStatus.INVALID);

        public RetakePolicy {
            if (maxRetakes != null && maxRetakes < 1) {
                throw new IllegalArgumentException("maxRetakes must be at least one");
            }
            if (finalUnresolvedReviewStatus != null
                    && finalUnresolvedReviewStatus != ClassificationStatus.VALID
                    && finalUnresolvedReviewStatus != ClassificationStatus.INVALID) {
                throw new IllegalArgumentException("Final unresolved review status must be VALID or INVALID");
            }
        }

        private RetakePolicy withDefaults() {
            return new RetakePolicy(maxRetakes == null ? DEFAULT.maxRetakes : maxRetakes,
                    finalUnresolvedReviewStatus == null
                            ? DEFAULT.finalUnresolvedReviewStatus : finalUnresolvedReviewStatus);
        }
    }

    public record Variable(String name, CategoryType evaluationType, List<String> codes, Boolean notApplicable) {
        public boolean acceptsNotApplicable() {
            return notApplicable == null || notApplicable;
        }
    }

    public record Dependency(
            String whenVariable,
            String whenCode,
            String requireVariable,
            Semantic requiredSemantic) {}

    public enum Semantic {
        APPLICABLE,
        APPLICABLE_OR_NOT,
        NOT_APPLICABLE
    }
}
