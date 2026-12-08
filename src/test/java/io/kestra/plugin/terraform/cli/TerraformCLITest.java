package io.kestra.plugin.terraform.cli;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTaskException;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.scripts.exec.scripts.models.DockerOptions;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;
import io.kestra.plugin.scripts.runner.docker.Docker;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class TerraformCLITest {

    @Inject
    private RunContextFactory runContextFactory;

    @Test
    @SuppressWarnings("unchecked")
    void run() throws Exception {
        String environmentKey = "MY_KEY";
        String environmentValue = "MY_VALUE";

        TerraformCLI.TerraformCLIBuilder<?, ?> terraformBuilder = TerraformCLI.builder()
            .id(IdUtils.create())
            .type(TerraformCLI.class.getName())
            .docker(DockerOptions.builder().image("hashicorp/terraform").entryPoint(Collections.emptyList()).build())
            .commands(Property.ofValue(List.of("terraform version")));

        TerraformCLI runner = terraformBuilder.build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, runner, Map.of("environmentKey", environmentKey, "environmentValue", environmentValue));

        ScriptOutput scriptOutput = runner.run(runContext);
        assertThat(scriptOutput.getExitCode(), is(0));

        runner = terraformBuilder
            .env(Property.ofValue(Map.of("{{ inputs.environmentKey }}", "{{ inputs.environmentValue }}")))
            .beforeCommands(Property.ofValue(List.of("terraform init")))
            .commands(
                Property.ofValue(
                    List.of(
                        "echo \"::{\\\"outputs\\\":{" +
                            "\\\"customEnv\\\":\\\"$" + environmentKey + "\\\"" +
                            "}}::\"",
                        "terraform validate | tr -d ' \n' | xargs -0 -I {} echo '::{\"outputs\":{}}::'"
                    )
                )
            )
            .build();

        scriptOutput = runner.run(runContext);
        assertThat(scriptOutput.getExitCode(), is(0));
        assertThat(scriptOutput.getVars().get("customEnv"), is(environmentValue));
    }

    @Test
    void failsWhenAnEarlyCommandFails() throws Exception {
        TerraformCLI runner = TerraformCLI.builder()
            .id(IdUtils.create())
            .type(TerraformCLI.class.getName())
            .docker(DockerOptions.builder().image("hashicorp/terraform").entryPoint(Collections.emptyList()).build())
            .commands(
                Property.ofValue(
                    List.of(
                        "terraform thiscommanddoesnotexist",
                        "terraform version"
                    )
                )
            )
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, runner, Map.of());

        assertThrows(RunnableTaskException.class, () -> runner.run(runContext));
    }

    @Test
    void toStringDoesNotExposeEnvSecrets() throws Exception {
        var task = TerraformCLI.builder()
            .id(IdUtils.create())
            .type(TerraformCLI.class.getName())
            .commands(Property.ofValue(List.of("echo")))
            .env(Property.ofValue(Map.of("SECRET_KEY", "super-secret-value")))
            .build();
        // render caches the value on the property, as run() does
        TestsUtils.mockRunContext(runContextFactory, task, Map.of()).render(task.getEnv()).asMap(String.class, String.class);

        assertThat(task.toString(), not(containsString("super-secret-value")));
    }

    @Test
    void tasksDifferingOnlyInInheritedEnvAreNotEqual() {
        var id = IdUtils.create();
        var taskRunner = Docker.instance();
        assertThat(task(id, taskRunner, "us-east-1"), not(is(task(id, taskRunner, "eu-west-1"))));
    }

    private static TerraformCLI task(String id, Docker taskRunner, String region) {
        return TerraformCLI.builder()
            .id(id)
            .type(TerraformCLI.class.getName())
            .taskRunner(taskRunner)
            .commands(Property.ofValue(List.of("terraform plan")))
            .env(Property.ofValue(Map.of("TF_VAR_region", region)))
            .build();
    }
}
