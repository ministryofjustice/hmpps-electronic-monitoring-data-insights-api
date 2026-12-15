#!/usr/bin/env bash
set -euo pipefail

readonly DEV_USERNAME="REPLACE_DEV_USERNAME"
readonly PREPROD_USERNAME="REPLACE_PREPROD_USERNAME"
readonly PROD_USERNAME="REPLACE_PROD_USERNAME"

fail() {
  echo "$*" >&2
  exit 1
}

validate_configuration() {
  [[ "$DEV_USERNAME" != "REPLACE_DEV_USERNAME" ]] || fail "
ERROR: DEV_USERNAME must be updated before running this script.
"

  [[ "$PREPROD_USERNAME" != "REPLACE_PREPROD_USERNAME" ]] || fail "
ERROR: PREPROD_USERNAME must be updated before running this script.
"

  [[ "$PROD_USERNAME" != "REPLACE_PROD_USERNAME" ]] || fail "
ERROR: PROD_USERNAME must be updated before running this script.
"
}

require_commands() {
  for cmd in kubectl jq; do
    command -v "$cmd" >/dev/null 2>&1 || fail "$cmd is required"
  done
}

#
# Environment selection
#
select_environment() {
  cat >&2 <<EOF
Select an environment:
1) Dev
2) Pre-prod
3) Prod
EOF

  read -rp "Environment [1-3]: " choice || fail "No environment selected"

  case "$choice" in
    1)
      ENVIRONMENT="dev"
      AUTH_HOST="sign-in-dev"
      USERNAME="$DEV_USERNAME"
      ;;
    2)
      ENVIRONMENT="preprod"
      AUTH_HOST="sign-in-preprod"
      USERNAME="$PREPROD_USERNAME"
      ;;
    3)
      ENVIRONMENT="prod"
      AUTH_HOST="sign-in"
      USERNAME="$PROD_USERNAME"
      ;;
    *)
      fail "Invalid environment selection"
      ;;
  esac
}

#
# Token definitions
#
readonly TOKENS=(
  "EMDI API Token|ui-client-creds|CLIENT_CREDS_CLIENT_ID|CLIENT_CREDS_CLIENT_SECRET"
  "Manage Users API Token|ui-client-creds|CLIENT_CREDS_CLIENT_ID|CLIENT_CREDS_CLIENT_SECRET"
  "CPR API Token|api-client-creds|CPR_API_CLIENT_ID|CPR_API_CLIENT_SECRET"
  "Access Control API Token|api-client-creds|PROBATION_ACCESS_CONTROL_API_CLIENT_ID|PROBATION_ACCESS_CONTROL_API_CLIENT_SECRET"
  "Probation Search API Token|api-client-creds|PROBATION_SEARCH_API_CLIENT_ID|PROBATION_SEARCH_API_CLIENT_SECRET"
  "Probation Integration API Token|api-client-creds|PROBATION_INT_API_CLIENT_ID|PROBATION_INT_API_CLIENT_SECRET"
)

select_token() {
  echo >&2
  echo "Select a token for $ENVIRONMENT:" >&2

  for i in "${!TOKENS[@]}"; do
    echo "$((i + 1))) ${TOKENS[$i]%%|*}" >&2
  done

  read -rp "Token [1-${#TOKENS[@]}]: " choice \
    || fail "No token selected"

  [[ "$choice" =~ ^[0-9]+$ ]] || fail "Invalid token selection"

  (( choice >= 1 && choice <= ${#TOKENS[@]} )) \
    || fail "Invalid token selection"

  IFS='|' read -r \
    TOKEN_NAME \
    SECRET_SUFFIX \
    CLIENT_ID_KEY \
    CLIENT_SECRET_KEY \
    <<< "${TOKENS[$((choice - 1))]}"
}

#
# Service configuration
#
configure_service() {
  SERVICE_NAME="hmpps-electronic-monitoring-data-insights"
  POD_PREFIX="hmpps-em-data-insights-${ENVIRONMENT}-service-pod"

  NAMESPACE="${SERVICE_NAME}-${ENVIRONMENT}"
  SECRET_NAME="${SERVICE_NAME}-${SECRET_SUFFIX}"
}

get_client_auth() {
  kubectl -n "$NAMESPACE" get secret "$SECRET_NAME" -o json |
    jq -er \
      --arg id "$CLIENT_ID_KEY" \
      --arg secret "$CLIENT_SECRET_KEY" '
        .data
        | [.[$id], .[$secret]]
        | if all(.[]; type == "string" and length > 0)
          then map(@base64d) | join(":") | @base64
          else empty
          end
      '
}

find_service_pod() {
  kubectl -n "$NAMESPACE" get pods -o json |
    jq -er \
      --arg prefix "${POD_PREFIX}-" \
      --arg environment "$ENVIRONMENT" '
        [.items[]
          | select(.status.phase == "Running")
          | .metadata.name] as $pods

        | first($pods[] | select(startswith($prefix)))

        // (
          if $environment != "dev"
          then first($pods[] | select(contains("service-pod")))
          else empty
          end
        )
      '
}

request_token() {
  local auth_url
  auth_url="https://${AUTH_HOST}.hmpps.service.justice.gov.uk/auth/oauth/token?grant_type=client_credentials&username=${USERNAME}"

  local client_auth
  client_auth=$(get_client_auth) \
    || fail "Could not read credentials from $SECRET_NAME"

  local pod
  pod=$(find_service_pod) \
    || fail "Could not find a running service pod"

  echo "Requesting $TOKEN_NAME using username $USERNAME via $pod..." >&2

  kubectl -n "$NAMESPACE" exec "$pod" -- \
    curl -fsS \
      -X POST \
      "$auth_url" \
      -H "Authorization: Basic $client_auth"
}

copy_to_clipboard() {
  local token="$1"

  if command -v pbcopy >/dev/null 2>&1; then
    printf '%s' "$token" | pbcopy
    echo "Token copied to clipboard." >&2
  fi
}

#
# Main
#
validate_configuration
require_commands
select_environment
select_token
configure_service

response=$(request_token) \
  || fail "Failed to retrieve token"

token=$(jq -er '.access_token' <<< "$response") \
  || fail "No access token returned"

echo "$token"
copy_to_clipboard "$token"