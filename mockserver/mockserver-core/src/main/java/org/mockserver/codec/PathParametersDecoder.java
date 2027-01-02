package org.mockserver.codec;

import com.google.common.base.Joiner;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.NottableString;
import org.mockserver.model.Parameters;
import org.mockserver.url.PercentDecoding;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.mockserver.model.NottableString.string;

public class PathParametersDecoder {

    private static final Pattern PATH_VARIABLE_NAME_PATTERN = Pattern.compile("\\{[.;]?([^*]+)\\*?}");

    /**
     * @return the names of the path parameters a path matcher such as {@code /pets/{petId}} declares, in order
     */
    public static List<String> pathParameterNames(NottableString path) {
        List<String> names = new ArrayList<>();
        for (String matcherPathPart : path.getValue().split("/")) {
            Matcher pathParameterName = PATH_VARIABLE_NAME_PATTERN.matcher(matcherPathPart);
            if (pathParameterName.matches()) {
                names.add(pathParameterName.group(1));
            }
        }
        return names;
    }

    public String validatePath(HttpRequest matcher) {
        String error = "";
        if (matcher.getPath() != null) {
            if (matcher.getPathParameters() != null && !matcher.getPathParameters().isEmpty()) {
                List<String> actualParameterNames = pathParameterNames(matcher.getPath());
                List<String> expectedParameterNames = matcher.getPathParameters().keySet().stream().map(NottableString::getValue).collect(Collectors.toList());
                if (!expectedParameterNames.equals(actualParameterNames)) {
                    error = "path parameters specified " + expectedParameterNames + " but found " + actualParameterNames + " in path matcher";
                }
            }
        }
        return error;
    }

    public NottableString normalisePathWithParametersForMatching(HttpRequest matcher) {
        NottableString result = null;
        if (matcher.getPath() != null) {
            if (matcher.getPathParameters() != null && !matcher.getPathParameters().isEmpty()) {
                String value = matcher.getPath().getValue();
                if (value.contains("{")) {
                    List<String> pathParts = new ArrayList<>();
                    for (String pathPart : matcher.getPath().getValue().split("/")) {
                        Matcher pathParameterName = PATH_VARIABLE_NAME_PATTERN.matcher(pathPart);
                        if (pathParameterName.matches()) {
                            pathParts.add(".*");
                        } else {
                            pathParts.add(pathPart);
                        }
                    }
                    result = string(Joiner.on("/").join(pathParts) + (value.endsWith("/") ? "/" : ""));
                } else {
                    result = matcher.getPath();
                }
            } else {
                result = matcher.getPath();
            }
        }
        // Unable to load API spec attribute paths.'/pets/{petId}'. Declared path parameter petId needs to be defined as a path parameter in path or operation level
        return result;
    }

    public Parameters extractPathParameters(HttpRequest matcher, HttpRequest matched) {
        Parameters parsedParameters = matched.getPathParameters() != null ? matched.getPathParameters().clone() : new Parameters();
        if (matcher.getPathParameters() != null && !matcher.getPathParameters().isEmpty()) {
            String[] matcherPathParts = getPathParts(matcher.getPath());
            String[] matchedPathParts = getPathParts(matched.getPath());
            if (matcherPathParts.length != matchedPathParts.length) {
                throw new IllegalArgumentException("expected path " + matcher.getPath().getValue() + " has " + matcherPathParts.length + " parts but path " + matched.getPath().getValue() + " has " + matchedPathParts.length + " part" + (matchedPathParts.length > 1 ? "s " : " "));
            }
            for (int i = 0; i < matcherPathParts.length; i++) {
                Matcher pathParameterName = PATH_VARIABLE_NAME_PATTERN.matcher(matcherPathParts[i]);
                if (pathParameterName.matches()) {
                    String parameterName = pathParameterName.group(1);
                    List<String> parameterValues = new ArrayList<>();
                    Matcher pathParameterValue = Pattern.compile("[.;]?(?:" + Pattern.quote(parameterName) + "=)?([^,]++)[.,;]?").matcher(matchedPathParts[i]);
                    while (pathParameterValue.find()) {
                        parameterValues.add(pathParameterValue.group(1));
                    }
                    if (isPercentDecodedAfterSplitting(matcher, parameterName) && !PATH_VARIABLE_NAME_PATTERN.matcher(matchedPathParts[i]).matches()) {
                        // values a previous match wrote back are already split and decoded, so take them from the path again
                        parsedParameters.remove(parameterName);
                        if (!parameterValues.isEmpty()) {
                            parsedParameters.withEntry(parameterName, parameterValues);
                        }
                        continue;
                    }
                    List<String> existingValues = parsedParameters.getValues(parameterName);
                    List<String> decodedByAnEarlierMatch = null;
                    List<String> newValues = new ArrayList<>();
                    for (String value : parameterValues) {
                        if (!existingValues.contains(value)) {
                            newValues.add(value);
                            String decoded = !existingValues.isEmpty() && value.indexOf('%') >= 0 ? PercentDecoding.decode(value) : value;
                            if (!decoded.equals(value) && existingValues.contains(decoded)) {
                                if (decodedByAnEarlierMatch == null) {
                                    decodedByAnEarlierMatch = new ArrayList<>();
                                }
                                decodedByAnEarlierMatch.add(decoded);
                            }
                        }
                    }
                    if (decodedByAnEarlierMatch != null) {
                        // an OpenAPI match wrote these back decoded; this expectation matches the values as sent
                        List<String> retained = new ArrayList<>(existingValues);
                        retained.removeAll(decodedByAnEarlierMatch);
                        retained.removeAll(parameterValues);
                        retained.addAll(parameterValues);
                        parsedParameters.remove(parameterName);
                        parsedParameters.withEntry(parameterName, retained);
                    } else if (!newValues.isEmpty()) {
                        parsedParameters.withEntry(parameterName, newValues);
                    }
                }
            }
        }
        return parsedParameters;
    }

    /**
     * @return whether {@link ExpandedParameterDecoder#splitPathParameters} percent-decodes this parameter: one whose
     * matcher name has the {@code array} or {@code object} schema type an OpenAPI expectation gives it
     */
    static boolean isPercentDecodedAfterSplitting(HttpRequest matcher, String parameterName) {
        NottableString name = matcher.getPathParameters().firstKey(parameterName);
        return name != null && isPercentDecodedAfterSplitting(name);
    }

    static boolean isPercentDecodedAfterSplitting(NottableString name) {
        return "array".equals(name.getSchemaType()) || "object".equals(name.getSchemaType());
    }

    private String[] getPathParts(NottableString path) {
        return path != null ? Arrays.stream(Strings.CS.removeStart(path.getValue(), "/").split("/")).filter(StringUtils::isNotBlank).toArray(String[]::new) : new String[0];
    }
}
