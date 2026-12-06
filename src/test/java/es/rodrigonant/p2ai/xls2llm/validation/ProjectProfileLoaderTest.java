package es.rodrigonant.p2ai.xls2llm.validation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import com.fasterxml.jackson.databind.ObjectMapper;

class ProjectProfileLoaderTest {
    @Test
    void resolvesMarkdownInstructionReferencesRelativeToProfile() {
        ProjectProfile profile = new ProjectProfileLoader(
                new DefaultResourceLoader(),
                new ObjectMapper(),
                "classpath:profile-loader-test/fixture.json")
                .getProfile();

        String instructions = profile.promptInstructions();
        assertTrue(instructions.contains("Fixture preference content"), instructions);
        assertFalse(instructions.contains("${preferencias.md}"));
    }

    @Test
    void acceptsLegacyDependenciesPropertyAsAliasForHardRules() throws Exception {
        String legacyProfile = """
                {"projectId":"fixture","version":"test","dependencies":[]}
                """;

        ProjectProfile profile = new ObjectMapper().readValue(legacyProfile, ProjectProfile.class);

        assertNotNull(profile.hardRules());
        assertTrue(profile.hardRules().isEmpty());
    }
}
