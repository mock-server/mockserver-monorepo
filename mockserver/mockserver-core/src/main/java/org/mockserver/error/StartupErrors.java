package org.mockserver.error;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.server.initialize.ExpectationInitializerException;
import org.mockserver.socket.BindFailure;
import org.mockserver.socket.tls.CertificateConfigurationException;
import org.mockserver.validator.SchemaProblem;

import javax.net.ssl.SSLException;
import java.net.BindException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Why MockServer could not start, as one error: what failed, where (the setting, port or file) and how to fix it. Its
 * text never shows the value of a credential setting, and carries no stack trace, which only a DEBUG log gives.
 */
public final class StartupErrors {

    private static final String SUMMARY = "MockServer could not start: ";
    private static final Pattern BINDING_PORT = Pattern.compile("binding MockServer to port (\\d+)");
    private static final Pattern PORT_IN_MESSAGE = Pattern.compile("port (\\d+)");
    private static final String DEBUG_FOR_THE_STACK_TRACE = "start MockServer with -l DEBUG (or mockserver.logLevel=DEBUG) to log the stack trace";

    private StartupErrors() {
    }

    /**
     * Whether {@code failure} is still reported as it was before this format.
     */
    public static boolean keepsItsOwnReport(Throwable failure) {
        ExpectationInitializerException initializer = ExceptionUtils.throwableOfType(failure, ExpectationInitializerException.class);
        return initializer != null && initializer.isOpenAPI();
    }

    public static MockServerError describe(Throwable failure) {
        return describe(failure, configuredSecrets());
    }

    static MockServerError describe(Throwable failure, List<String> secrets) {
        return classify(failure).credentials(Credentials.of(secrets)).build();
    }

    private static MockServerError.Builder classify(Throwable failure) {
        Throwable bind = BindFailure.find(failure);
        if (bind != null) {
            return portNotBound(failure, bind);
        }
        ExpectationInitializerException initializer = ExceptionUtils.throwableOfType(failure, ExpectationInitializerException.class);
        if (initializer != null) {
            String reason = initializer.getCause() != null ? reason(initializer.getCause()) : initializer.getMessage();
            boolean isClass = "class".equals(initializer.getSourceType());
            return MockServerError.error(ErrorKind.INVALID_EXPECTATION, SUMMARY + "the initialization " + initializer.getSourceType() + " " + initializer.getSource() + " did not load")
                .problem(because(reason))
                .setting("failOnInitializationError", "true")
                .fix((isClass ? "put the class on the classpath, or correct initializationClass," : "correct the file")
                    + " and start MockServer again, or set failOnInitializationError=false to start without what did not load");
        }
        Throwable certificate = certificateFailure(failure);
        if (certificate != null) {
            return MockServerError.error(ErrorKind.INVALID_SETTING, SUMMARY + "a TLS certificate or private key could not be used")
                .problem(because(reason(certificate)))
                .fix("check that x509CertificatePath and privateKeyPath, or certificateAuthorityCertificate and certificateAuthorityPrivateKey,"
                    + " name readable PEM files that belong together, then start MockServer again");
        }
        IllegalArgumentException invalid = ExceptionUtils.throwableOfType(failure, IllegalArgumentException.class);
        if (invalid != null) {
            Throwable ours = ours(failure);
            return MockServerError.error(ErrorKind.INVALID_SETTING, SUMMARY + reason(ours != null ? ours : invalid))
                .fix("correct the setting named, then start MockServer again");
        }
        Throwable ours = ours(failure);
        return MockServerError.error(ErrorKind.INTERNAL_ERROR, SUMMARY + reason(ours != null ? ours : ExceptionUtils.getRootCause(failure)))
            .fix(DEBUG_FOR_THE_STACK_TRACE + ", and report the problem if it repeats");
    }

    private static MockServerError.Builder portNotBound(Throwable failure, Throwable bind) {
        String port = port(failure, bind);
        String where = port != null ? "port " + port : "a port";
        BindFailure.Reason reason = BindFailure.reason(bind);
        MockServerError.Builder error;
        String fix;
        switch (reason) {
            case IN_USE:
                error = MockServerError.error(ErrorKind.PORT_IN_USE, SUMMARY + where + " is already in use");
                fix = "stop the application using " + where + (port != null ? " (lsof -nP -iTCP:" + port + " -sTCP:LISTEN finds it)" : "") + ", or start MockServer on another port, such as -p 1081, or -p 0 for a free one";
                break;
            case PERMISSION_DENIED:
                error = MockServerError.error(ErrorKind.INVALID_SETTING, SUMMARY + "this process is not permitted to bind " + where);
                fix = "choose a port this process may bind, above 1023 unless it has the privilege, or -p 0 for a free one";
                break;
            case ADDRESS_NOT_AVAILABLE:
                error = MockServerError.error(ErrorKind.INVALID_SETTING, SUMMARY + where + " could not be bound, as the address to listen on is not one of this machine's");
                fix = "set localBoundIP to an address of this machine, or leave it unset to listen on every address";
                break;
            default:
                error = MockServerError.error(ErrorKind.INVALID_SETTING, SUMMARY + where + " could not be bound");
                if (bind instanceof BindException && bind.getMessage() != null && !bind.getMessage().isEmpty()) {
                    error.problem(because(bind.getMessage()));
                }
                fix = "choose a port this process may bind, above 1023 unless it has the privilege, or -p 0 for a free one";
                break;
        }
        if (port != null) {
            error.setting("serverPort", port);
        }
        return error.fix(fix);
    }

    // the deepest of MockServer's own exceptions with a message, which explains the failure; null when there is none
    private static Throwable ours(Throwable failure) {
        Throwable ours = null;
        for (Throwable cause : ExceptionUtils.getThrowableList(failure)) {
            if (cause.getClass().getName().startsWith("org.mockserver.") && cause.getMessage() != null) {
                ours = cause;
            }
        }
        return ours;
    }

    // a reason the summary names the place of
    private static SchemaProblem because(String reason) {
        return SchemaProblem.problem(SchemaProblem.Kind.OTHER, reason).build();
    }

    private static String port(Throwable failure, Throwable bind) {
        for (Throwable cause : ExceptionUtils.getThrowableList(failure)) {
            Matcher binding = BINDING_PORT.matcher(String.valueOf(cause.getMessage()));
            if (binding.find()) {
                return binding.group(1);
            }
        }
        Matcher inMessage = PORT_IN_MESSAGE.matcher(String.valueOf(bind.getMessage()));
        return inMessage.find() ? inMessage.group(1) : null;
    }

    private static Throwable certificateFailure(Throwable failure) {
        Throwable configured = ExceptionUtils.throwableOfType(failure, CertificateConfigurationException.class);
        if (configured != null) {
            return configured;
        }
        Throwable ssl = ExceptionUtils.throwableOfType(failure, SSLException.class);
        if (ssl != null) {
            return ssl;
        }
        return ExceptionUtils.throwableOfType(failure, GeneralSecurityException.class);
    }

    /**
     * Why {@code failure} happened, in one line: the first message in its chain, or the type of an exception that
     * carries none. Malformed JSON is described by its position, without the text the parser quotes.
     */
    public static String reason(Throwable failure) {
        JsonProcessingException malformed = ExceptionUtils.throwableOfType(failure, JsonProcessingException.class);
        if (malformed != null) {
            return MockServerError.malformedJson(malformed).getMessage();
        }
        MockServerErrorException houseError = ExceptionUtils.throwableOfType(failure, MockServerErrorException.class);
        if (houseError != null) {
            // its getMessage() is the whole text form, with its own fix, kind and docs lines
            return houseError.getError().getMessage();
        }
        for (Throwable cause : ExceptionUtils.getThrowableList(failure)) {
            if (cause instanceof ClassNotFoundException || cause instanceof NoClassDefFoundError) {
                return "the class " + cause.getMessage() + " is not on the classpath";
            }
            if (cause.getMessage() != null && !cause.getMessage().isBlank()) {
                return cause.getMessage();
            }
        }
        return failure == null ? "an unknown error" : failure.getClass().getSimpleName();
    }

    /**
     * The value of every credential setting given as a system property, environment variable or property-file entry,
     * so the text of a failure that quotes one shows a redacted value in its place.
     */
    static List<String> configuredSecrets() {
        List<String> secrets = new ArrayList<>();
        System.getProperties().forEach((name, value) -> {
            if (name instanceof String && value instanceof String && ConfigurationProperties.isSensitivePropertyName((String) name)) {
                secrets.add((String) value);
            }
        });
        for (Map.Entry<String, String> variable : System.getenv().entrySet()) {
            if (variable.getKey().startsWith("MOCKSERVER_")
                && !variable.getValue().equals(ConfigurationProperties.redactSensitiveEnvironmentVariableValue(variable.getKey(), variable.getValue()))) {
                secrets.add(variable.getValue());
            }
        }
        ConfigurationProperties.PROPERTIES.forEach((name, value) -> {
            if (name instanceof String && value instanceof String && ConfigurationProperties.isSensitivePropertyName((String) name)) {
                secrets.add((String) value);
            }
        });
        return secrets;
    }
}
