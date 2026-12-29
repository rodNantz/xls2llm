package es.rodrigonant.p2ai.xls2llm.validation;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;

@Component
public class ProjectProfileLoader {
    private static final String DEFAULT_PROFILE = "classpath:profiles/nordeste-eleicoes-2022/1.0.0.json";
    private static final Pattern RESOURCE_REFERENCE = Pattern.compile("\\$\\{([^{}]+)}");

    private final ProjectProfile profile;

    @Autowired
    public ProjectProfileLoader(ResourceLoader resourceLoader, ObjectMapper objectMapper,
			@Value("${xls2llm.profile:classpath:profiles/nordeste-eleicoes-2022/1.0.0.json}") String profilePath) {
        try {
            Resource resource = resourceLoader.getResource(profilePath == null || profilePath.isBlank() ? DEFAULT_PROFILE : profilePath);
            try (InputStream stream = resource.getInputStream()) {
                this.profile = resolveInstructionReferences(
                        objectMapper.readValue(stream, ProjectProfile.class), resource);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Unable to load the default project profile", e);
        }
    }

    public ProjectProfileLoader(ProjectProfile profile) {
        this.profile = profile;
    }

    public ProjectProfile getProfile() {
        return profile;
    }

    private ProjectProfile resolveInstructionReferences(ProjectProfile source, Resource profileResource)
            throws IOException {
        List<String> sections = source.instructionSections() == null
                ? null
                : source.instructionSections().stream()
                        .map(section -> resolveReferences(section, profileResource))
                        .toList();
        return new ProjectProfile(
                source.projectId(), source.version(), source.model(), source.title(), source.description(),
                source.source(), resolveReferences(source.instructions(), profileResource), source.variables(),
                source.notApplicableAliases(), source.notApplicableOutput(), source.hardRules(), sections,
                source.retakePolicy());
    }

    private String resolveReferences(String text, Resource profileResource) {
        if (text == null || text.isEmpty()) return text;
        Matcher matcher = RESOURCE_REFERENCE.matcher(text);
        StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            String filename = matcher.group(1);
            if (!filename.matches("[A-Za-z0-9_-]+\\.md")) {
                throw new IllegalStateException("Unsupported prompt resource reference: " + filename);
            }
            try {
                Resource fragment = profileResource.createRelative(filename);
                if (!fragment.exists()) {
                    throw new IllegalStateException("Prompt resource not found beside profile: " + filename);
                }
                String contents;
                try (InputStream input = fragment.getInputStream()) {
                    contents = new String(input.readAllBytes(), StandardCharsets.UTF_8).trim();
                }
                matcher.appendReplacement(resolved, Matcher.quoteReplacement(contents));
            } catch (IOException e) {
                throw new IllegalStateException("Unable to load prompt resource: " + filename, e);
            }
        }
        matcher.appendTail(resolved);
        return resolved.toString();
    }
}
