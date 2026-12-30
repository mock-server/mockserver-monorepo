# The website's site list. scripts/release/components/versioned-site.sh
# adds a line before the closing brace and repoints latest_version on each
# major/minor release, so keep the closing brace alone on its line.
# Account-specific values are not here: see docs/operations/website.md.

latest_version = "9-4"

sites = {
  "5-10" = { bucket_name = "aws-website-mockserver-5-10" }
  "5-11" = { bucket_name = "aws-website-mockserver-5-11" }
  "5-12" = { bucket_name = "aws-website-mockserver-5-12" }
  "5-13" = { bucket_name = "aws-website-mockserver-5-13" }
  "5-14" = { bucket_name = "aws-website-mockserver-5-14" }
  "5-15" = { bucket_name = "aws-website-mockserver-nb9hq" }
  "6-0" = { bucket_name = "aws-website-mockserver-6-0" }
  "6-1" = { bucket_name = "aws-website-mockserver-6-1" }
  "7-0" = { bucket_name = "aws-website-mockserver-7-0" }
  "7-1" = { bucket_name = "aws-website-mockserver-7-1" }
  "7-2" = { bucket_name = "aws-website-mockserver-7-2" }
  "7-3" = { bucket_name = "aws-website-mockserver-7-3" }
  "7-4" = { bucket_name = "aws-website-mockserver-7-4" }
  "7-5" = { bucket_name = "aws-website-mockserver-7-5" }
  "7-6" = { bucket_name = "aws-website-mockserver-7-6" }
  "8-0" = { bucket_name = "aws-website-mockserver-8-0" }
  "9-0" = { bucket_name = "aws-website-mockserver-9-0" }
  "9-1" = { bucket_name = "aws-website-mockserver-9-1" }
  "9-2" = { bucket_name = "aws-website-mockserver-9-2" }
  "9-3" = { bucket_name = "aws-website-mockserver-9-3" }
  "9-4" = { bucket_name = "aws-website-mockserver-9-4" }
}
