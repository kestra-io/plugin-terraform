package io.kestra.plugin.terraform.cli;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTaskException;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.core.utils.IdUtils;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.scripts.exec.scripts.models.DockerOptions;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;
import io.kestra.plugin.scripts.runner.docker.Docker;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class TerraformCLITest {

    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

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
    void exposesTypedOutputsAndRedactsSensitiveOnes() throws Exception {
        var logs = new CopyOnWriteArrayList<LogEntry>();
        TestsUtils.receive(logQueue, either ->
        {
            if (either.isLeft()) {
                logs.add(either.getLeft());
            }
        });

        // outputs.sh parses the layout of `terraform output -json`, the pinned tag shows whether a failure comes from a change in latest
        for (var image : List.of("hashicorp/terraform", "hashicorp/terraform:1.5.7")) {
            var task = task(
                builder -> builder.containerImage(Property.ofValue(image)).inputFiles(Map.of("main.tf", """
                    output "name" { value = "kestra" }
                    output "ips" { value = ["10.0.0.1", "10.0.0.2"] }
                    output "tags" { value = { env = "prod", sizes = [1, 2] } }
                    output "large" { value = join(",", [for i in range(1000) : "0123456789012345678901234567890123456789"]) }
                    output "password" {
                      value     = "TOPSECRET1"
                      sensitive = true
                    }
                    output "credentials" {
                      value     = { key = "TOPSECRET2", list = ["TOPSECRET3"] }
                      sensitive = true
                    }
                    """)),
                "terraform init -input=false", "terraform apply -auto-approve -input=false -no-color", "terraform output -raw name"
            );
            var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

            var output = task.run(runContext);

            assertThat(output.getExitCode(), is(0));
            assertThat(output.getOutputs().get("name"), is("kestra"));
            assertThat(output.getOutputs().get("ips"), is(List.of("10.0.0.1", "10.0.0.2")));
            assertThat(output.getOutputs().get("tags"), is(Map.of("env", "prod", "sizes", List.of(1, 2))));
            assertThat(((String) output.getOutputs().get("large")).split(",").length, is(1000));
            assertThat(output.getOutputs().get("password"), is("(sensitive value)"));
            assertThat(output.getOutputs().get("credentials"), is("(sensitive value)"));
            assertThat(output.getVars(), is(anEmptyMap()));
            assertThat(String.valueOf(output.getOutputs()), not(containsString("TOPSECRET")));

            // logged after the outputs are printed, so a leak would already be in the queue
            runContext.logger().info("done-marker {}", image);
            TestsUtils.awaitLog(logs, log -> log.getMessage().contains("done-marker %s".formatted(image)));
        }

        assertThat(logs.stream().map(LogEntry::getMessage).toList().toString(), not(containsString("TOPSECRET")));
    }

    @Test
    void exposesOutputsWhenCommandsChangeTheShellState() throws Exception {
        var task = task(
            builder -> builder.inputFiles(Map.of("sub/main.tf", "output \"name\" { value = \"kestra\" }")),
            "cd sub", "out=plan.txt", "terraform init -input=false", "terraform apply -auto-approve -input=false"
        );

        var output = task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

        assertThat(output.getOutputs().get("name"), is("kestra"));
    }

    @Test
    void returnsEmptyOutputsWithoutState() throws Exception {
        var task = task("terraform version");

        var output = task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

        assertThat(output.getExitCode(), is(0));
        assertThat(output.getOutputs(), is(anEmptyMap()));
    }

    @Test
    void doesNotReadOutputsByDefault() throws Exception {
        var task = task(
            builder -> builder.fetchOutputs(Property.ofValue(false)).inputFiles(Map.of("main.tf", "output \"name\" { value = \"kestra\" }")),
            "terraform init -input=false", "terraform apply -auto-approve -input=false"
        );

        var output = task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

        assertThat(output.getExitCode(), is(0));
        assertThat(output.getOutputs(), is(anEmptyMap()));
    }

    @Test
    void rendersBeforeCommandsOnceWithRunnerVariables() throws Exception {
        var beforeCommands = JacksonMapper.ofJson().writeValueAsString(List.of("cd {{ workingDir }}", "kestra_raw='{% raw %}{{ notAVariable }}{% endraw %}'"));
        var task = task(
            // an expression, as from YAML: ofValue would skip rendering
            builder -> builder.beforeCommands(Property.ofExpression(beforeCommands)),
            "echo \"::{\\\"outputs\\\":{\\\"raw\\\":\\\"$kestra_raw\\\"}}::\""
        );

        var output = task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

        assertThat(output.getVars(), is(Map.of("raw", "{{ notAVariable }}")));
    }

    @Test
    void doesNotLeakOutputsInAnUnexpectedLayout() throws Exception {
        // shell functions defined by the commands shadow the binary, so the layout is under our control
        for (var json : List.of(
            "{\"s\":{\"sensitive\":true,\"type\":\"string\",\"value\":\"TOPSECRET\"}}",
            "{\n    \"s\": {\n        \"sensitive\": true,\n        \"type\": \"string\",\n        \"value\": \"TOPSECRET\"\n    }\n}"
        )) {
            var task = task("terraform() { printf '%%b' '%s'; }".formatted(json));

            var output = task.run(TestsUtils.mockRunContext(runContextFactory, task, Map.of()));

            assertThat(output.getExitCode(), is(0));
            assertThat(output.getOutputs(), is(anEmptyMap()));
        }
    }

    @Test
    void failsWhenTheLastCommandFailsWithoutFailFast() throws Exception {
        var task = task(builder -> builder.failFast(Property.ofValue(false)), "terraform version", "terraform thiscommanddoesnotexist");
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        assertThrows(RunnableTaskException.class, () -> task.run(runContext));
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

    private static TerraformCLI task(String... commands) {
        return task(builder ->
        {
        }, commands);
    }

    private static TerraformCLI task(Consumer<TerraformCLI.TerraformCLIBuilder<?, ?>> customizer, String... commands) {
        var builder = TerraformCLI.builder()
            .id(IdUtils.create())
            .type(TerraformCLI.class.getName())
            .fetchOutputs(Property.ofValue(true))
            .commands(Property.ofValue(List.of(commands)));
        customizer.accept(builder);
        return builder.build();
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
