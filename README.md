# Wire™

[![Wire logo](https://github.com/wireapp/wire/blob/master/assets/header-small.png?raw=true)](https://wire.com/jobs/)

This repository is part of the source code of Wire. You can find more information at [wire.com](https://wire.com) or by contacting opensource@wire.com.

You can find the published source code at [github.com/wireapp/wire](https://github.com/wireapp/wire), and the apk of the latest release at [https://wire.com/en/download/](https://wire.com/en/download/).

For licensing information, see the attached LICENSE file and the list of third-party licenses at [wire.com/legal/licenses/](https://wire.com/legal/licenses/).

If you compile the open source software that we make available from time to time to develop your own mobile, desktop or web application, and cause that application to connect to our servers for any purposes, we refer to that resulting application as an “Open Source App”.  All Open Source Apps are subject to, and may only be used and/or commercialized in accordance with, the Terms of Use applicable to the Wire Application, which can be found at https://wire.com/legal/#terms.  Additionally, if you choose to build an Open Source App, certain restrictions apply, as follows:

a. You agree not to change the way the Open Source App connects and interacts with our servers; b. You agree not to weaken any of the security features of the Open Source App; c. You agree not to use our servers to store data for purposes other than the intended and original functionality of the Open Source App; d. You acknowledge that you are solely responsible for any and all updates to your Open Source App.

For clarity, if you compile the open source software that we make available from time to time to develop your own mobile, desktop or web application, and do not cause that application to connect to our servers for any purposes, then that application will not be deemed an Open Source App and the foregoing will not apply to that application.

No license is granted to the Wire trademark and its associated logos, all of which will continue to be owned exclusively by Wire Swiss GmbH. Any use of the Wire trademark and/or its associated logos is expressly prohibited without the express prior written consent of Wire Swiss GmbH.

# github-app


## Features

Here's a list of features included in this project:

| Name                                                   | Description                                      |
|--------------------------------------------------------|--------------------------------------------------|
| `/health`                                              | Healthcheck endpoint returning HTTP OK 200.      |
| `/{conversation_id}/{conversation_domain}`             | Receive signed GitHub repository webhooks.       |
| `/actions/{conversation_id}/{conversation_domain}`     | Receive workflow-authored GitHub Actions text.   |

### Repository webhook notifications

The existing webhook endpoint provides centralized notifications rendered by this service. It supports
these GitHub Actions-related repository webhook events:

| GitHub event | Supported action | Notification |
|--------------|------------------|--------------|
| Workflow runs (`workflow_run`) | `completed` | One summary for the completed workflow run. |
| Workflow jobs (`workflow_job`) | `completed` | One notification for each completed job in the workflow run. |

All completed conclusions are reported, including successful, failed, cancelled, skipped, and timed-out
results when GitHub provides them. Other actions, such as `requested`, `queued`, and `in_progress`, are
accepted by the endpoint but do not produce a Wire message.

Use `/github webhook help` in the Wire conversation for its URL, secret, and setup instructions.

### Workflow-authored GitHub Actions notifications

Use `/github actions help` in the Wire conversation to obtain the complete endpoint URL and Actions
token. Store them as `WIRE_WEBHOOK_URL` and `WIRE_ACTIONS_TOKEN` respectively.

The action accepts these inputs:

| Input | Required | Description |
|-------|----------|-------------|
| `webhook-url` | Yes | Complete `/actions/{conversation_id}/{conversation_domain}` URL. |
| `token` | Yes | Dedicated Actions bearer token. |
| `text` | Yes | Complete message text to send without service-side formatting. |

```yaml
- name: Notify Wire on failure
  if: failure() || cancelled()
  uses: wireapp/github-app/.github/actions/notify-wire@v1
  with:
    webhook-url: ${{ secrets.WIRE_WEBHOOK_URL }}
    token: ${{ secrets.WIRE_ACTIONS_TOKEN }}
    text: |
      CI failed for ${{ github.repository }} on `${{ github.ref_name }}`.
      Run: ${{ github.server_url }}/${{ github.repository }}/actions/runs/${{ github.run_id }}
```

## Wire commands

| Command | Description |
|---------|-------------|
| `/github map <github-login> @Wire user` | Register or replace an author mapping for this conversation; select the user with Wire’s mention picker. |
| `/github map <github-login> @me` | Map a GitHub handle to yourself in this conversation; no mention picker required. |
| `/github map list` | List all GitHub handles and Wire display names in this conversation, without mentions or notifications. |
| `/github unmap <github-login>` | Remove a mapping in this conversation (case-insensitive GitHub handle). |
| `/github help` | List available commands and notification approaches. |
| `/github tokens` | Show or create the webhook secret and Actions token. |
| `/github webhook help` | Show repository webhook setup instructions. |
| `/github actions help` | Show the Actions endpoint, token usage, and reusable action example. |


Successful self mappings, selected-user mappings, and removals receive a ✅ reaction on the command. Failed operations receive ❌; invalid commands receive usage help.

Mappings are stored in Redis per conversation and preserve the registered login's capitalization.
Any conversation participant can register, replace, or remove a mapping. Use the same command again to update it. Removal deletes all capitalization variants of the handle.
`/github map list` lists mappings; use `/github map list @me` to map the GitHub handle `list`.

| Notification | Who receives a native Wire mention |
|--------------|-------------------------------------|
| PR review request | The mapped requested reviewer. No message is sent if the reviewer is not mapped. |
| PR review with `changes_requested` | The mapped PR author, excluding the reviewer, plus explicit body tags. |
| PR review, PR inline comment, issue/PR conversation comment | Explicit `@github-login` tags in the body, excluding the reviewer/comment author. |
| Issue opened, reopened, closed | Explicit tags in the rendered title/body, excluding the issue author. |
| Custom Actions message | Explicit tags in `text`. |
| Other repository notifications | Nobody. |

Automatic review requests and requested-changes author mentions also accept a unique mapping with different capitalization.
If mention resolution fails, notifications are still delivered as plain text. Tags inside
code spans or blocks currently follow the same mention rules as other text.

Explicit tags require `@` and exact capitalization: mapping `octocat` matches `@octocat`,
but not `octocat` or `@Octocat`. Unmapped tags remain text. Email addresses and URL paths
are excluded. Team review requests do not create individual notifications.
Enable **Pull requests** in the repository webhook settings to receive review requests.

## Building & Running

To build or run the project, you can use the IDE Run configuration with environment variables.

| Project            | Environment Variables                                                                               |
|--------------------|-----------------------------------------------------------------------------------------------------|
| `GitHub App (this)` | Please check [EnvironmentVariables.kt](src/main/kotlin/com/wire/github/util/EnvironmentVariables.kt) |
| `Wire App SDK`     | Please check [Wire App SDK](https://github.com/wireapp/wire-apps-jvm-sdk)                           |

An example of this project environment variables:
```
GHAPP_API_HOST=https://127.0.0.1/github
GHAPP_SERVER_PORT=8083
GHAPP_REDIS_URL=redis://username:password@host:port
WIRE_SDK_API_HOST=https://nginz-https.chala.wire.link
WIRE_SDK_API_TOKEN=myApiToken
WIRE_SDK_CRYPTOGRAPHY_STORAGE_PASSWORD=myDummyPasswordmyDummyPassword01
```

## Deployment
Currently, we are only deploying in our Integrations VM.

When a proper release is done we will update this section.
