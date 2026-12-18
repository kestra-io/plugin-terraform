# How to use the Terraform plugin

The `TerraformCLI` task runs any sequence of Terraform commands inside a container, making infrastructure provisioning a first-class step in a Kestra flow.

## Authentication

Terraform credentials are passed via environment variables in the `env` property rather than task properties. For AWS, set `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`; for GCP, set `GOOGLE_APPLICATION_CREDENTIALS` or pass service account key content. Use `{{ secret('NAME') }}` to inject values from [secrets](https://kestra.io/docs/concepts/secret) at runtime.

## Common properties

`containerImage` sets the Terraform image — defaults to the official `hashicorp/terraform` image. Pin a specific version (e.g., `hashicorp/terraform:1.9`) to ensure reproducible runs. `taskRunner` defaults to Docker and can be overridden for other execution environments.

## Tasks

`TerraformCLI` is the only task. Set `commands` to an ordered list of Terraform CLI arguments (e.g., `["terraform init", "terraform plan", "terraform apply -auto-approve"]`). Configuration files must be present in the working directory — use a preceding `Clone` task or [namespace files](https://kestra.io/docs/concepts/namespace-files) to make them available. On Kestra 2.1 and later, `durable: true` (beta) passes the keys a command printed as `::{"checkpoints": {...}}::` to the next attempt as `CHECKPOINTS_<KEY>` environment variables, so commands can skip the steps already done.

With `fetchOutputs: true`, every Terraform output is available after the commands succeed as `{{ outputs.<task_id>.outputs.<output_name> }}` with lists and maps kept typed, and sensitive outputs are replaced by `(sensitive value)`. Outputs are not read when the commands use `-chdir` (use `cd` instead), and need a POSIX shell `interpreter`. Reading them loads the state once more, from the remote backend when one is configured.

Only outputs Terraform marks sensitive are redacted. Declare a variable fed from `secret()` with `sensitive = true`, or mark the output `sensitive`, so its value is not stored in clear in the task outputs.

Configure remote state (S3, GCS, Azure Blob) inside your Terraform configuration rather than relying on local state — local state does not persist between executions. Backend configuration values can be injected via `env` or passed as `-backend-config` flags in `commands`.
