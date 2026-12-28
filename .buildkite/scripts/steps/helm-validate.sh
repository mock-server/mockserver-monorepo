#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

exec "$SCRIPT_DIR/../run-in-docker.sh" \
  -i alpine/helm:3.17.3 \
  --entrypoint sh \
  -- -c '
    errors=0

    for chart in helm/mockserver helm/mockserver-config; do
      if [ -d "$chart" ]; then
        echo "--- Linting $chart"
        helm lint "$chart" || errors=$((errors + 1))

        echo "--- Rendering $chart"
        helm template test-release "$chart" > /dev/null || errors=$((errors + 1))
      fi
    done

    echo "--- Rendering mockserver with inline config enabled"
    helm template test-release helm/mockserver \
      --set app.config.enabled=true \
      --set app.config.properties="mockserver.initializationJsonPath=/config/initializerJson.json" \
      --set-string "app.config.initializerJson=[{\"httpRequest\":{\"path\":\"/example\"}\,\"httpResponse\":{\"body\":\"response\"}}]" \
      > /dev/null || errors=$((errors + 1))

    echo "--- Rendering mockserver with ingress enabled"
    helm template test-release helm/mockserver \
      --set ingress.enabled=true \
      > /dev/null || errors=$((errors + 1))

    echo "--- Rendering mockserver with persistence enabled (chart-managed PVC)"
    helm template test-release helm/mockserver \
      --set app.persistence.enabled=true \
      > /dev/null || errors=$((errors + 1))

    echo "--- Rendering mockserver with persistence enabled (existing PVC)"
    helm template test-release helm/mockserver \
      --set app.persistence.enabled=true \
      --set app.persistence.existingClaimName=my-existing-pvc \
      > /dev/null || errors=$((errors + 1))

    # ASSERTING render: rendering to /dev/null only catches parse failures, not a
    # silently-dropped field. The pod-level securityContext is gated behind a
    # {{- with .Values.podSecurityContext }} block in deployment.yaml; a refactor
    # that drops that block renders cleanly but emits NO securityContext (issue
    # #2320, fix d2fb9a8cf). Set podSecurityContext.fsGroup and assert the rendered
    # Deployment actually contains it, so the regression fails the build.
    echo "--- Asserting podSecurityContext.fsGroup renders into the Deployment (issue #2320)"
    rendered_pod_sc=$(helm template test-release helm/mockserver \
      --set podSecurityContext.fsGroup=2000 2>/dev/null) || {
        echo "FAILED: helm template with podSecurityContext.fsGroup failed to render"
        errors=$((errors + 1))
        rendered_pod_sc=""
      }
    # fsGroup is a pod-level field rendered ONLY from the podSecurityContext block
    # (the container-level securityContext uses runAsUser/capabilities, never
    # fsGroup), so a single grep for it is the sole, sufficient discriminator —
    # drop the block and this line vanishes. (A separate securityContext: grep
    # would be inert: the container securityContext always renders it.)
    # A heredoc, not a here-string: this payload runs under busybox sh, which has no <<<.
    if grep -qE "^[[:space:]]+fsGroup:[[:space:]]+2000[[:space:]]*$" <<EOF; then
$rendered_pod_sc
EOF
      echo "PASS: podSecurityContext.fsGroup: 2000 present in rendered Deployment"
    else
      echo "FAILED: podSecurityContext.fsGroup: 2000 NOT rendered into the Deployment securityContext (issue #2320 regression)"
      errors=$((errors + 1))
    fi

    # The extensions volume must mount read-only at /extensions (the images put /extensions/* on the
    # classpath), carry the user volume source verbatim, and set the class list; absent by default.
    echo "--- Asserting extensions.volume mounts read-only at /extensions"
    rendered_ext=$(helm template test-release helm/mockserver \
      --set extensions.classes=com.acme.AcmeExtension \
      --set extensions.volume.configMap.name=acme-ext 2>/dev/null) || rendered_ext=""
    ext_mount=$(printf "%s\n" "$rendered_ext" | grep -A2 -E "^[[:space:]]+- name: extensions-volume$" | tr -s " " | tr "\n" "|")
    ext_ok=1
    case "$ext_mount" in *"mountPath: /extensions| readOnly: true|"*) ;; *) ext_ok=0 ;; esac
    case "$ext_mount" in *"configMap:| name: acme-ext|"*) ;; *) ext_ok=0 ;; esac
    case "$rendered_ext" in *"value: \"com.acme.AcmeExtension\""*) ;; *) ext_ok=0 ;; esac
    if [ "$ext_ok" -eq 1 ]; then
      echo "PASS: extensions volume, read-only mount and MOCKSERVER_EXTENSIONS rendered"
    else
      echo "FAILED: extensions.volume did not render a read-only /extensions mount with its volume source and class list: $ext_mount"
      errors=$((errors + 1))
    fi
    rendered_default=$(helm template test-release helm/mockserver 2>/dev/null) || rendered_default="RENDER-FAILED"
    case "$rendered_default" in
      *extensions-volume*|*MOCKSERVER_EXTENSION*|RENDER-FAILED)
        echo "FAILED: the default render failed, or mounts an extensions volume or sets an extension property"
        errors=$((errors + 1)) ;;
    esac

    # image.variant selects a published tag suffix; assert the exact rendered image so a template
    # edit cannot silently point pods at a tag that does not exist.
    assert_image() {
      expected="$1"; shift
      rendered=$(helm template test-release helm/mockserver "$@" 2>/dev/null | grep "image: mockserver/" || true)
      if [ "$(echo $rendered)" = "image: $expected" ]; then
        echo "PASS: $* -> $expected"
      else
        echo "FAILED: $* rendered \"$rendered\", expected image: $expected"
        errors=$((errors + 1))
      fi
    }
    echo "--- Asserting image.variant renders the published tag"
    app_version=$(sed -n "s/^appVersion: *//p" helm/mockserver/Chart.yaml | tr -d "\"")
    assert_image "mockserver/mockserver:mockserver-$app_version"
    assert_image "mockserver/mockserver:mockserver-$app_version-http3" --set image.variant=http3
    assert_image "mockserver/mockserver:mockserver-snapshot-graaljs" --set image.snapshot=true --set image.variant=graaljs
    assert_image "mockserver/mockserver:custom-tag" --set image.variant=http3 --set image.repositoryNameAndTag=mockserver/mockserver:custom-tag
    if helm template test-release helm/mockserver --set image.variant=bogus >/dev/null 2>&1; then
      echo "FAILED: image.variant=bogus rendered; the schema enum must reject it"
      errors=$((errors + 1))
    else
      echo "PASS: image.variant=bogus rejected by the schema"
    fi

    # Opt-in hardening values (PDB, NetworkPolicy, HPA, spread, priority, restricted profile,
    # PrometheusRule): each must render its resource when on, and the default must render none.
    # render_has <description> <template> <needle> <helm args...>: renders only templates/<template>
    # and fails unless it contains needle. The render is flattened (runs of spaces squeezed, each
    # newline turned into "|"), so a needle like "drop:| - ALL|" pins consecutive lines.
    render_has() {
      desc="$1"; template="$2"; needle="$3"; shift 3
      out=$(helm template test-release helm/mockserver --show-only "templates/$template" "$@" 2>&1) || { echo "FAILED: $desc: render failed: $out"; errors=$((errors + 1)); return; }
      flat=$(printf "%s\n" "$out" | tr -s " " | tr "\n" "|")
      case "$flat" in
        *"$needle"*) echo "PASS: $desc" ;;
        *) echo "FAILED: $desc: \"$needle\" not rendered in templates/$template"; errors=$((errors + 1)) ;;
      esac
    }
    # render_fails <description> <expected message> <helm args...>: the chart must refuse this
    # combination with its own message, not fail for some unrelated reason.
    render_fails() {
      desc="$1"; message="$2"; shift 2
      if out=$(helm template test-release helm/mockserver "$@" 2>&1); then
        echo "FAILED: $desc rendered; the chart must refuse it"; errors=$((errors + 1))
      else
        case "$out" in
          *"$message"*) echo "PASS: $desc refused" ;;
          *) echo "FAILED: $desc failed without \"$message\": $out"; errors=$((errors + 1)) ;;
        esac
      fi
    }
    echo "--- Asserting the opt-in hardening values render only when enabled"
    case "$rendered_default" in
      *"kind: PodDisruptionBudget"*|*"kind: NetworkPolicy"*|*"kind: HorizontalPodAutoscaler"*|*"kind: PrometheusRule"*|*topologySpreadConstraints*|*priorityClassName*|*seccompProfile*|*"name: tmp"*)
        echo "FAILED: the default render contains an opt-in hardening resource or field"; errors=$((errors + 1)) ;;
      *"replicas: 1"*) echo "PASS: default render has none of the opt-in hardening values and keeps replicas: 1" ;;
      *) echo "FAILED: the default render lost replicas: 1"; errors=$((errors + 1)) ;;
    esac
    pdb=poddisruptionbudget.yaml
    netpol=networkpolicy.yaml
    deploy=deployment.yaml
    labels="matchLabels:| app: mockserver| release: test-release|"
    render_has "podDisruptionBudget renders maxUnavailable 1 for this release" $pdb "maxUnavailable: 1| selector:| $labels" --set podDisruptionBudget.enabled=true
    render_has "podDisruptionBudget.minAvailable renders" $pdb "spec:| minAvailable: 2| selector:|" --set podDisruptionBudget.enabled=true --set podDisruptionBudget.minAvailable=2 --set podDisruptionBudget.maxUnavailable=null
    render_fails "podDisruptionBudget with both minAvailable and maxUnavailable" "set exactly one of minAvailable or maxUnavailable" --set podDisruptionBudget.enabled=true --set podDisruptionBudget.minAvailable=1
    render_has "networkPolicy selects the release pods" $netpol "podSelector:| $labels policyTypes:| - Ingress|" --set networkPolicy.enabled=true
    render_has "networkPolicy admits the server port" $netpol "ingress:| - ports:| - port: serviceport| protocol: TCP| from:|" --set networkPolicy.enabled=true
    render_has "networkPolicy admits only this namespace by default" $netpol "from:| # Only pods in this namespace; an empty from list would allow every source.| - podSelector: {}|" --set networkPolicy.enabled=true
    render_has "networkPolicy opens JGroups between clustered pods" $netpol "- port: jgroups| protocol: TCP| from:| - podSelector:| $labels" --set networkPolicy.enabled=true --set clustering.enabled=true
    render_has "networkPolicy.ingressFrom renders" $netpol "from:| - namespaceSelector:| matchLabels:| kubernetes.io/metadata.name: team-a|" --set networkPolicy.enabled=true --set "networkPolicy.ingressFrom[0].namespaceSelector.matchLabels.kubernetes\.io/metadata\.name=team-a"
    render_has "autoscaling renders an HPA on the CPU request" horizontalpodautoscaler.yaml "kind: HorizontalPodAutoscaler|" --set autoscaling.enabled=true --set resources.requests.cpu=250m
    render_has "autoscaling targets the release Deployment" horizontalpodautoscaler.yaml "kind: Deployment| name: test-release-mockserver| minReplicas: 1| maxReplicas: 3|" --set autoscaling.enabled=true --set resources.requests.cpu=250m
    hpa_render=$(helm template test-release helm/mockserver --set autoscaling.enabled=true --set resources.requests.cpu=250m --show-only templates/deployment.yaml 2>&1) || hpa_render="RENDER-FAILED"
    case "$hpa_render" in
      *"replicas:"*|RENDER-FAILED) echo "FAILED: with autoscaling on the Deployment must leave replicas to the HPA"; errors=$((errors + 1)) ;;
      *) echo "PASS: autoscaling leaves replicas to the HPA" ;;
    esac
    render_fails "autoscaling CPU target without resources.requests.cpu" "needs resources.requests.cpu" --set autoscaling.enabled=true
    render_has "topologySpreadConstraints gets the release labelSelector" $deploy "topologySpreadConstraints:| - labelSelector:| $labels maxSkew: 1|" --set "topologySpreadConstraints[0].maxSkew=1" --set "topologySpreadConstraints[0].topologyKey=topology.kubernetes.io/zone" --set "topologySpreadConstraints[0].whenUnsatisfiable=ScheduleAnyway"
    render_has "priorityClassName renders" $deploy "priorityClassName: \"high-priority\"|" --set priorityClassName=high-priority
    render_has "restricted profile drops ALL capabilities" $deploy "capabilities:| drop:| - ALL|" --set restrictedSecurityContext.enabled=true
    render_has "restricted profile sets seccomp RuntimeDefault" $deploy "seccompProfile:| type: RuntimeDefault|" --set restrictedSecurityContext.enabled=true
    render_has "restricted profile sets runAsNonRoot" $deploy "runAsNonRoot: true|" --set restrictedSecurityContext.enabled=true
    render_has "restricted profile makes the root filesystem read-only" $deploy "readOnlyRootFilesystem: true|" --set restrictedSecurityContext.enabled=true
    render_has "restricted profile disables privilege escalation" $deploy "readOnlyRootFilesystem: true| allowPrivilegeEscalation: false| capabilities:|" --set restrictedSecurityContext.enabled=true
    render_has "restricted profile mounts a writable /tmp" $deploy "- name: tmp| mountPath: /tmp|" --set restrictedSecurityContext.enabled=true
    render_has "restricted profile backs /tmp with an emptyDir" $deploy "- name: tmp| emptyDir: {}|" --set restrictedSecurityContext.enabled=true
    render_has "restricted profile points dynamic certificates at the emptyDir" $deploy "- name: MOCKSERVER_CERTIFICATE_DIRECTORY_TO_SAVE_DYNAMIC_SSL_CERTIFICATE|" --set restrictedSecurityContext.enabled=true
    render_fails "restricted profile with sidecar.transparentProxy" "cannot be combined with sidecar.transparentProxy" --set restrictedSecurityContext.enabled=true --set sidecar.transparentProxy=true
    render_fails "restricted profile without a numeric app.runAsUser" "needs a numeric non-zero app.runAsUser" --set restrictedSecurityContext.enabled=true --set app.runAsUser=""
    for alert in MockServerDown MockServerReplicasUnavailable MockServerHeapNearLimit MockServerDroppingLogEvents MockServerEvictingLogEntries MockServerEvictingExpectations MockServerForwardErrors; do
      render_has "prometheusRule renders $alert" prometheusrule.yaml "- alert: $alert| expr:" --set prometheusRule.enabled=true
    done
    render_has "prometheusRule thresholds accept --set strings" prometheusrule.yaml "> 0.8| for: 15m|" --set prometheusRule.enabled=true --set prometheusRule.heapUsedRatio=0.8 --set prometheusRule.forwardErrorRatio=0.1
    render_has "prometheusRule forward-error threshold accepts --set strings" prometheusrule.yaml "[5m]))) > 0.1| for: 10m|" --set prometheusRule.enabled=true --set prometheusRule.forwardErrorRatio=0.1
    # Every selector in every alert expression must be scoped to this release, or one release
    # alerts on another release in the same cluster.
    selectors=$(helm template test-release helm/mockserver --namespace team-x --set prometheusRule.enabled=true --set clustering.enabled=true --show-only templates/prometheusrule.yaml 2>&1 | grep "expr:" | grep -o "{[^}]*}" || true)
    unscoped=$(printf "%s\n" "$selectors" | grep -vE "namespace=\"team-x\", (service|deployment)=\"test-release-mockserver\"" || true)
    if [ "$(printf "%s\n" "$selectors" | grep -c "{")" -lt 12 ] || [ -n "$unscoped" ]; then
      echo "FAILED: prometheusRule alert selectors not all scoped to the release: ${unscoped:-fewer than 12 selectors}"; errors=$((errors + 1))
    else
      echo "PASS: every prometheusRule alert selector is scoped to the release namespace and service"
    fi
    render_has "prometheusRule adds the cluster alert when clustered" prometheusrule.yaml "- alert: MockServerClusterMembersMissing| expr:" --set prometheusRule.enabled=true --set clustering.enabled=true
    case "$(helm template test-release helm/mockserver --set prometheusRule.enabled=true 2>&1)" in
      *MockServerClusterMembersMissing*) echo "FAILED: the cluster alert rendered without clustering"; errors=$((errors + 1)) ;;
      *) echo "PASS: the cluster alert renders only with clustering" ;;
    esac

    if [ "$errors" -eq 0 ]; then
      echo "All Helm validations passed"
    else
      echo "FAILED: $errors validation(s) failed"
    fi
    exit $((errors > 0))
  '
