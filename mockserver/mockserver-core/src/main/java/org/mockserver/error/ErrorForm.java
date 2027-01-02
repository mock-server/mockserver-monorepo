package org.mockserver.error;

import org.mockserver.model.HttpRequest;

import java.util.List;
import java.util.Locale;

/**
 * The two forms an error is written in. The request's {@code Accept} header chooses one; with no preference between
 * them (no header, {@code *}{@code /*}, or equal weights) the endpoint's own form is kept, so existing callers see
 * the content type they always have.
 */
public enum ErrorForm {
    TEXT("text/plain; charset=utf-8"),
    JSON("application/json; charset=utf-8");

    private final String contentType;

    ErrorForm(String contentType) {
        this.contentType = contentType;
    }

    public String contentType() {
        return contentType;
    }

    /**
     * The form {@code request} asks for, or {@code endpointForm} when it asks for neither over the other.
     */
    public static ErrorForm negotiate(HttpRequest request, ErrorForm endpointForm) {
        List<String> accept = request == null ? null : request.getHeader("accept");
        if (accept == null || accept.isEmpty()) {
            return endpointForm;
        }
        Weight json = new Weight();
        Weight text = new Weight();
        for (String header : accept) {
            if (header == null) {
                continue;
            }
            // bounded: a header is limited by maxHeaderSize, and only the first 64 ranges are read
            String[] ranges = header.split(",", 65);
            for (int i = 0; i < Math.min(ranges.length, 64); i++) {
                String[] parts = ranges[i].split(";");
                String range = parts[0].trim().toLowerCase(Locale.ROOT);
                double quality = quality(parts);
                json.offer(range, "application", "json", quality);
                text.offer(range, "text", "plain", quality);
            }
        }
        if (!json.specific && !text.specific || json.quality == text.quality) {
            return endpointForm;
        }
        return json.quality > text.quality ? JSON : TEXT;
    }

    private static double quality(String[] parts) {
        for (int i = 1; i < parts.length; i++) {
            String parameter = parts[i].trim();
            if (parameter.length() > 2 && (parameter.charAt(0) == 'q' || parameter.charAt(0) == 'Q') && parameter.charAt(1) == '=') {
                try {
                    double quality = Double.parseDouble(parameter.substring(2).trim());
                    return quality >= 0 && quality <= 1 ? quality : 0;
                } catch (NumberFormatException notANumber) {
                    return 0;
                }
            }
        }
        return 1;
    }

    // the weight of the most specific range that covers one media type, as RFC 9110 section 12.5.1 orders them
    private static final class Weight {
        private int precedence = -1;
        private double quality;
        private boolean specific;

        void offer(String range, String type, String subtype, double offered) {
            int rangePrecedence;
            if (range.equals(type + "/" + subtype) || range.startsWith(type + "/") && range.endsWith("+" + subtype)) {
                // application/problem+json and the other +json types ask for JSON
                rangePrecedence = 2;
            } else if (range.equals(type + "/*")) {
                rangePrecedence = 1;
            } else if (range.equals("*/*")) {
                rangePrecedence = 0;
            } else {
                return;
            }
            if (rangePrecedence > precedence) {
                precedence = rangePrecedence;
                quality = offered;
                specific = rangePrecedence > 0;
            }
        }
    }
}
