package io.kestra.plugin.terraform.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.kestra.core.models.annotations.Example;
import io.kestra.core.models.annotations.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTask;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.scripts.exec.AbstractExecScript;
import io.kestra.plugin.scripts.exec.scripts.models.DockerOptions;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;
import io.kestra.plugin.scripts.runner.docker.Docker;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
// callSuper = false: the inherited env has no @ToString.Exclude, keeps rendered secrets out
@ToString(callSuper = false)
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Run Terraform CLI commands in Docker",
    description = """
        Executes Terraform commands inside the task runner container. Defaults to the `hashicorp/terraform` image and assumes a remote state backend such as S3, GCS, or Terraform Cloud.
        The inherited `warningOnStdErr` and `runner` properties are ignored. The deprecated `docker` option only applies on Kestra 1.3, use `taskRunner`.
        Set `fetchOutputs: true` to expose the Terraform outputs as `{{ outputs.<task>.outputs.<name> }}` after the commands succeed.
        """
)
@Plugin(
    examples = {
        @Example(
            title = "Initialize Terraform, then create and apply the Terraform plan",
            full = true,
            code = """
                id: git_terraform
                namespace: company.team

                tasks:
                  - id: git
                    type: io.kestra.plugin.core.flow.WorkingDirectory
                    tasks:
                      - id: clone_repository
                        type: io.kestra.plugin.git.Clone
                        url: https://github.com/anna-geller/kestra-ci-cd
                        branch: main

                      - id: terraform
                        type: io.kestra.plugin.terraform.cli.TerraformCLI
                        beforeCommands:
                          - terraform init
                        inputFiles:
                          terraform.tfvars: |
                            username            = "cicd"
                            password            = "{{ secret('CI_CD_PASSWORD') }}"
                            hostname            = "https://demo.kestra.io"
                        commands:
                          - terraform plan
                          - terraform apply -auto-approve
                        env:
                          AWS_ACCESS_KEY_ID: "{{ secret('AWS_ACCESS_KEY_ID') }}"
                          AWS_SECRET_ACCESS_KEY: "{{ secret('AWS_SECRET_ACCESS_KEY') }}"
                          AWS_DEFAULT_REGION: "{{ secret('AWS_DEFAULT_REGION') }}"
                """
        ),
        @Example(
            title = "Apply a configuration, then use a Terraform output in a later task",
            full = true,
            code = """
                id: terraform_outputs
                namespace: company.team

                tasks:
                  - id: terraform
                    type: io.kestra.plugin.terraform.cli.TerraformCLI
                    fetchOutputs: true
                    inputFiles:
                      main.tf: |
                        output "instance_count" {
                          value = 2
                        }

                        output "instance_ips" {
                          value = ["10.0.0.1", "10.0.0.2"]
                        }
                    beforeCommands:
                      - terraform init -input=false
                    commands:
                      - terraform apply -auto-approve -input=false

                  - id: notify
                    type: io.kestra.plugin.core.log.Log
                    runIf: "{{ outputs.terraform.outputs.instance_count > 0 }}"
                    message: "First instance: {{ outputs.terraform.outputs.instance_ips[0] }}"
                """
        ),
        @Example(
            title = "Pin Terraform version and run validate then plan",
            full = true,
            code = """
                id: terraform_plan_only
                namespace: company.team

                tasks:
                  - id: terraform
                    type: io.kestra.plugin.terraform.cli.TerraformCLI
                    containerImage: hashicorp/terraform:1.6.6
                    beforeCommands:
                      - terraform init -input=false
                    commands:
                      - terraform validate -no-color
                      - terraform plan -input=false -no-color -out=tfplan
                    env:
                      TF_VAR_region: us-east-1
                      TF_TOKEN_app_terraform_io: "{{ secret('TF_API_TOKEN') }}"
                    outputFiles:
                      - tfplan
                """
        )
    }
)
public class TerraformCLI extends AbstractExecScript implements RunnableTask<TerraformCLI.Output> {
    private static final String DEFAULT_IMAGE = "hashicorp/terraform";
    private static final String OUTPUTS_SCRIPT = "outputs.sh";
    // Must match the key printed by outputs.sh
    private static final String OUTPUTS_KEY = "kestraTerraformOutputs";

    @Schema(
        title = "Primary Terraform CLI commands",
        description = """
            Main commands run through the `interpreter` (`/bin/sh -c` by default), e.g., `terraform plan` or `terraform apply -auto-approve`.
            """
    )
    @NotNull
    @PluginProperty(group = "main")
    protected Property<List<String>> commands;

    // Kept here: core has no docker property from 2.0, flows using it would fail validation
    @Schema(
        title = "Deprecated Docker options",
        description = "Use `taskRunner` instead of this legacy Docker configuration."
    )
    @PluginProperty(group = "deprecated")
    @Deprecated
    private DockerOptions docker;

    @Schema(
        title = "The task runner to use",
        description = "Task runners are provided by plugins, each have their own properties."
    )
    @PluginProperty(group = "execution")
    @Builder.Default
    @Valid
    private TaskRunner<?> taskRunner = Docker.instance();

    @Schema(
        title = "Task runner container image",
        description = "Used only when the task runner is container-based; defaults to `hashicorp/terraform`."
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    private Property<String> containerImage = Property.ofValue(DEFAULT_IMAGE);

    @Schema(
        title = "Expose the Terraform outputs as task outputs",
        description = """
            When `true`, the outputs are read with `terraform output -json` after the commands succeed and returned in `outputs`, with lists and maps kept typed. Sensitive outputs are replaced by `(sensitive value)` inside the container, their value never reaches the logs or the internal storage.
            Outputs are read from the working directory the commands ended in, so a plan-only run returns the last applied values, and commands using `-chdir` return none. This reads the state once more, from the remote backend when one is configured. Needs a POSIX shell `interpreter`, as the default `/bin/sh -c`.
            """
    )
    @Builder.Default
    @PluginProperty(group = "main")
    private Property<Boolean> fetchOutputs = Property.ofValue(false);

    @Override
    public Output run(RunContext runContext) throws Exception {
        var rFetchOutputs = runContext.render(this.fetchOutputs).as(Boolean.class).orElse(false);
        var commandsWrapper = this.commands(runContext)
            .withInterpreter(this.getInterpreter())
            .withBeforeCommandsWithOptions(true)
            .withCommands(this.commands);

        if (rFetchOutputs) {
            var beforeCommandsWithOutputs = new ArrayList<String>();
            beforeCommandsWithOutputs.add(outputsScript());
            beforeCommandsWithOutputs.addAll(commandsWrapper.renderCommands(runContext, this.getBeforeCommands()));
            // ofValue is not rendered again: the script stays out of Pebble and the user's commands are rendered once
            commandsWrapper = commandsWrapper.withBeforeCommands(Property.ofValue(beforeCommandsWithOutputs));
        } else {
            commandsWrapper = commandsWrapper.withBeforeCommands(this.getBeforeCommands());
        }

        var scriptOutput = commandsWrapper.run();

        var vars = new HashMap<>(scriptOutput.getVars());
        var outputs = vars.remove(OUTPUTS_KEY);
        if (rFetchOutputs && outputs == null) {
            runContext.logger().warn("Terraform outputs could not be read, `outputs` is empty. Add `terraform output` as the last command to see the error.");
        }

        return Output.builder()
            .vars(vars)
            .exitCode(scriptOutput.getExitCode())
            .outputFiles(scriptOutput.getOutputFiles())
            .stdOutLineCount(scriptOutput.getStdOutLineCount())
            .stdErrLineCount(scriptOutput.getStdErrLineCount())
            .taskRunner(scriptOutput.getTaskRunner())
            .outputs(outputs == null ? Map.of() : JacksonMapper.toMap(outputs))
            .build();
    }

    private static String outputsScript() throws IOException {
        try (var script = TerraformCLI.class.getResourceAsStream(OUTPUTS_SCRIPT)) {
            return new String(script.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Override
    protected DockerOptions injectDefaults(RunContext runContext, DockerOptions original) {
        if (original == null) {
            return null;
        }

        var builder = original.toBuilder();
        if (original.getImage() == null) {
            builder.image(DEFAULT_IMAGE);
        }
        if (original.getEntryPoint() == null || original.getEntryPoint().isEmpty()) {
            builder.entryPoint(List.of(""));
        }

        return builder.build();
    }

    @SuperBuilder
    @Getter
    public static class Output extends ScriptOutput {
        @Schema(
            title = "The Terraform outputs, by name",
            description = """
                Values keep their Terraform type (string, number, boolean, list, map). Sensitive outputs are replaced by `(sensitive value)`.
                Only outputs Terraform marks sensitive are redacted: declare a variable fed from `secret()` with `sensitive = true`, or mark the output `sensitive`, so its value is not stored in clear.
                Empty unless `fetchOutputs` is `true`, or if there is no Terraform state in the directory the commands ended in.
                """
        )
        @NotNull
        private final Map<String, Object> outputs;
    }
}
