package es.rodrigonant.p2ai.xls2llm.validation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonAlias;

import es.rodrigonant.p2ai.xls2llm.model.classification.CategoryType;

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
        List<String> instructionSections) {

    public String promptInstructions() {
        List<String> sections = new ArrayList<>();
        if (instructions != null && !instructions.isBlank()) sections.add(instructions);
        if (instructionSections != null) sections.addAll(instructionSections);
        return String.join("\n", sections);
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
