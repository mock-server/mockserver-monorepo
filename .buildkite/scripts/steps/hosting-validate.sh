#!/usr/bin/env bash
# Static checks for examples/hosting and the alert rules: every JSON/YAML file parses, every
# MockServer image tag is the chart's appVersion, the per-team Helm values render the resources
# they promise, and promtool accepts both the example rules file and the chart's PrometheusRule.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
RUN="$SCRIPT_DIR/../run-in-docker.sh"
PROMETHEUS_IMAGE="prom/prometheus:v3.1.0@sha256:6559acbd5d770b15bb3c954629ce190ac3cbbdb2b7f1c30f0385c4e05104e218"
RENDERED=".tmp/hosting-validate"

rm -rf "${REPO_ROOT:?}/$RENDERED"
trap 'rm -rf "${REPO_ROOT:?}/$RENDERED"' EXIT

echo "--- :ruby: parse examples/hosting and examples/prometheus, check image tags"
"$RUN" -i ruby:3.3 -- ruby -ryaml -rjson -e '
  version = File.read("helm/mockserver/Chart.yaml")[/^appVersion:\s*"?([^"\s]+)"?/, 1] or abort "no appVersion in Chart.yaml"
  files = Dir.glob("examples/{hosting,prometheus}/**/*.{json,yaml,yml}").sort
  abort "FAILED: no example files found" if files.empty?
  errors = 0
  files.each do |file|
    begin
      file.end_with?(".json") ? JSON.parse(File.read(file)) : YAML.safe_load(File.read(file), aliases: true)
      puts "PASS: #{file} parses"
    rescue StandardError => e
      puts "FAILED: #{file} does not parse: #{e.message}"
      errors += 1
    end
    File.read(file).scan(/\b(?:mockserver\/mockserver|t2x9c0i6\/mockserver):([^\s"}]+)/).flatten.each do |tag|
      unless tag.end_with?(version)
        puts "FAILED: #{file} uses image tag #{tag}, expected one ending in #{version}"
        errors += 1
      end
    end
  end
  # Every server-owned metric an alert reads must be one the server registers, with the labels it
  # registers. Only a counter is exposed with "_total" (the client appends it); a histogram adds
  # _bucket, _count and _sum. Labels that Prometheus adds to every scraped target are always allowed.
  dir = "mockserver/mockserver-core/src/main/java/org/mockserver/metrics"
  src = File.read("#{dir}/Metrics.java")
  jvm = File.read("#{dir}/JvmMetricsCollector.java")
  kinds = {}
  labels = Hash.new { |h, k| h[k] = [] }
  src.scan(/\b(Counter|CounterWithCallback|Gauge|GaugeWithCallback|Histogram)\.builder\(\)(.*?)\.register\(/m).each do |kind, chain|
    name = chain[/\A\s*\.name\("([a-z0-9_]+)"\)/, 1] or next
    kinds[name] = kind
    labels[name] = chain.scan(/\.labelNames\(([^)]*)\)/).flatten.join(",").scan(/"([a-z0-9_]+)"/).flatten
  end
  src.scan(/names\.put\(Name\.\w+, "([a-z0-9_]+)"\)/).flatten.each { |name| kinds[name] = "Counter" }
  jvm_labels = jvm.scan(/(?:Labels\.of\(|^)\s*"([a-z_]+)",\s*(?:label\(|")/).flatten.uniq
  jvm.scan(/"((?:jvm|netty)_[a-z0-9_]+)"/).flatten.each { |name| kinds[name] = "Gauge"; labels[name] = jvm_labels }
  abort "FAILED: no metric names found in Metrics.java / JvmMetricsCollector.java" if kinds.size < 20
  abort "FAILED: no counters or label names found in Metrics.java" unless kinds.value?("Counter") && labels.values.any?(&:any?)
  abort "FAILED: no labels found in JvmMetricsCollector.java" unless jvm_labels.include?("area")
  target_labels = %w[namespace service pod instance job container endpoint]
  exposed = lambda do |metric|
    return metric if kinds.key?(metric) && !kinds[metric].start_with?("Counter")
    base = metric.delete_suffix("_total")
    return base if base != metric && kinds[base].to_s.start_with?("Counter")
    base = metric.sub(/_(?:bucket|count|sum)\z/, "")
    return base if base != metric && kinds[base] == "Histogram"
    nil
  end
  rule_files = ["helm/mockserver/templates/prometheusrule.yaml", "examples/prometheus/mockserver-alerts.yaml"]
  rule_files.each do |file|
    exprs = File.read(file).scan(/^\s*expr:\s*(.*)$/).flatten
    abort "FAILED: #{file} has no alert expressions" if exprs.size < 5
    used = []
    exprs.each do |expr|
      metrics = expr.scan(/\b((?:mock_server|jvm|netty)_[a-z0-9_]+)\b/).flatten.uniq
      used.concat(metrics)
      allowed = target_labels + metrics.flat_map { |m| labels[exposed.call(m).to_s] }
      expr.scan(/\b((?:mock_server|jvm|netty)_[a-z0-9_]+)\{([^}]*)\}/).each do |metric, selector|
        selector.scan(/\b([a-zA-Z_][a-zA-Z0-9_]*)\s*(?:=~|!~|!=|=)\s*"/).flatten.each do |label|
          next if target_labels.include?(label) || labels[exposed.call(metric).to_s].include?(label)
          puts "FAILED: #{file} selects #{metric} on label #{label}, which the server does not register for it"
          errors += 1
        end
      end
      expr.scan(/\b(?:by|without)\s*\(([^)]*)\)/).flatten.flat_map { |g| g.split(",").map(&:strip) }.each do |label|
        next if allowed.include?(label)
        puts "FAILED: #{file} groups by label #{label}, which no metric in its expression has"
        errors += 1
      end
    end
    used.uniq!
    abort "FAILED: #{file} names no server metrics" if used.empty?
    used.each do |metric|
      if exposed.call(metric)
        puts "PASS: #{file} metric #{metric} is registered by the server"
      else
        puts "FAILED: #{file} uses metric #{metric}, which the server does not expose under that name"
        errors += 1
      end
    end
  end
  exit(errors > 0 ? 1 : 0)
'

echo "--- :helm: render the per-team values and the PrometheusRule"
"$RUN" -i alpine/helm:3.17.3 --entrypoint sh -- -c '
  set -euo pipefail
  errors=0
  values=examples/hosting/kubernetes-per-team/values-team.yaml
  helm lint helm/mockserver -f "$values"
  # has <template> <needle>: the per-team render of templates/<template> contains needle. Each
  # needle is scoped to one template so another resource (the helm test pod) cannot satisfy it.
  has() {
    out=$(helm template mockserver helm/mockserver --namespace team-a -f "$values" --show-only "templates/$1")
    case "$(printf "%s\n" "$out" | tr -s " " | tr "\n" "|")" in
      *"$2"*) echo "PASS: per-team values render $2 in templates/$1" ;;
      *) echo "FAILED: per-team values do not render $2 in templates/$1"; errors=$((errors + 1)) ;;
    esac
  }
  has networkpolicy.yaml "kind: NetworkPolicy|"
  has networkpolicy.yaml "- namespaceSelector:| matchLabels:| kubernetes.io/metadata.name: monitoring|"
  has service.yaml "type: ClusterIP|"
  has deployment.yaml "seccompProfile:| type: RuntimeDefault|"
  has deployment.yaml "capabilities:| drop:| - ALL|"
  has deployment.yaml "limits:| memory: 512Mi|"
  has deployment.yaml "- name: MOCKSERVER_METRICS_ENABLED| value: \"true\"|"
  mkdir -p '"$RENDERED"'
  for variant in standalone clustered; do
    extra=""
    [ "$variant" = clustered ] && extra="--set clustering.enabled=true"
    file='"$RENDERED"'/chart-rules-$variant.yaml
    # shellcheck disable=SC2086
    helm template mockserver helm/mockserver --set prometheusRule.enabled=true $extra \
      --show-only templates/prometheusrule.yaml \
      | sed -n "/^spec:/,\$p" | sed "1d; s/^  //" > "$file"
    grep -q "^groups:" "$file" || { echo "FAILED: $file has no rule groups"; errors=$((errors + 1)); }
  done
  exit $((errors > 0))
'

echo "--- :prometheus: promtool check rules"
promtool_out=$("$RUN" -i "$PROMETHEUS_IMAGE" --entrypoint promtool -- check rules \
  examples/prometheus/mockserver-alerts.yaml \
  "$RENDERED/chart-rules-standalone.yaml" \
  "$RENDERED/chart-rules-clustered.yaml" 2>&1) || { echo "$promtool_out"; echo "FAILED: promtool check rules"; exit 1; }
echo "$promtool_out"
# promtool reports "0 rules found" with rc 0 for an empty group, so require each file's count.
for expected in "examples/prometheus/mockserver-alerts.yaml=8" "$RENDERED/chart-rules-standalone.yaml=7" "$RENDERED/chart-rules-clustered.yaml=8"; do
  file="${expected%=*}"
  count="${expected##*=}"
  found=$(printf '%s\n' "$promtool_out" | awk -v f="Checking $file" '$0 == f { getline; print $2; exit }')
  if [ "$found" != "$count" ]; then
    echo "FAILED: promtool found ${found:-no} rules in $file, expected $count"
    exit 1
  fi
  echo "PASS: $file has $count rules"
done

# No CI image ships systemd, so the unit file is only checked to exist; run
# `systemd-analyze verify` on a Linux host when changing it.
test -s "$REPO_ROOT/examples/hosting/systemd/mockserver.service"
echo "SKIP: systemd-analyze verify (no CI image ships systemd)"
echo "All hosting example validations passed"
