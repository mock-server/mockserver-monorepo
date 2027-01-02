package org.mockserver.mock.action.http;

import org.mockserver.configuration.Configuration;
import org.mockserver.httpclient.NettyHttpClient;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.logging.RepeatedFailureLog;
import org.mockserver.mock.action.ExpectationCallback;
import org.mockserver.mock.action.ExpectationForwardAndResponseCallback;
import org.mockserver.mock.action.ExpectationForwardCallback;
import org.mockserver.model.HttpClassCallback;
import org.mockserver.model.HttpRequest;
import org.slf4j.event.Level;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

/**
 * @author jamesdbloom
 */
public class HttpForwardClassCallbackActionHandler extends HttpForwardAction {

    public HttpForwardClassCallbackActionHandler(MockServerLogger mockServerLogger, Configuration configuration, NettyHttpClient httpClient) {
        super(mockServerLogger, configuration, httpClient);
    }

    // a callback that fails, fails on every request it matches: the same line is logged at most once a minute, with a count
    private final RepeatedFailureLog repeatedFailures = new RepeatedFailureLog();

    private void logRepeatedFailure(LogEntry failure) {
        logRepeatedFailure("", failure);
    }

    // the exception class is in the key, so two exceptions with the same message, or none, are logged on their own
    private void logRepeatedFailure(String where, LogEntry failure) {
        String exception = failure.getThrowable() != null ? failure.getThrowable().getClass().getName() : "";
        repeatedFailures.log(mockServerLogger, where + failure.getLogLevel() + " " + exception + " " + failure.getMessageFormat(), failure);
    }

    public HttpForwardActionResult handle(HttpClassCallback httpClassCallback, HttpRequest request) {
        return invokeCallbackMethod(httpClassCallback, request);
    }

    private Class<?> loadCallbackClass(HttpClassCallback httpClassCallback, HttpRequest request) {
        try {
            return CallbackClassLoaderResolver.resolveClassLoader().loadClass(httpClassCallback.getCallbackClass());
        } catch (ClassNotFoundException e) {
            logRepeatedFailure(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpRequest(request)
                    .setCorrelationId(request.getLogCorrelationId())
                    .setMessageFormat("ClassNotFoundException - while trying to instantiate forward callback class \"" + httpClassCallback.getCallbackClass() + "\"")
                    .setThrowable(e)
            );
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private <T extends ExpectationCallback> T instantiateCallback(Class<?> expectationCallbackClass, HttpClassCallback httpClassCallback, Class<T> callbackClass, HttpRequest request) {
        if (expectationCallbackClass == null) {
            return null;
        }
        try {
            if (callbackClass.isAssignableFrom(expectationCallbackClass)) {
                Constructor<? extends T> constructor = (Constructor<? extends T>) expectationCallbackClass.getConstructor();
                return constructor.newInstance();
            } else {
                if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                    logRepeatedFailure(
                        new LogEntry()
                            .setLogLevel(Level.WARN)
                            .setHttpRequest(request)
                            .setCorrelationId(request.getLogCorrelationId())
                            .setMessageFormat(httpClassCallback.getCallbackClass() + " does not implement " + callbackClass.getName() + " required for forwarded requests with class callback")
                    );
                }
            }
        } catch (NoSuchMethodException e) {
            logRepeatedFailure(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpRequest(request)
                    .setCorrelationId(request.getLogCorrelationId())
                    .setMessageFormat("NoSuchMethodException - while trying to create default constructor on " + callbackClass.getSimpleName() + " class \"" + httpClassCallback.getCallbackClass() + "\"")
                    .setThrowable(e)
            );
        } catch (InvocationTargetException | InstantiationException | IllegalAccessException e) {
            logRepeatedFailure(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpRequest(request)
                    .setCorrelationId(request.getLogCorrelationId())
                    .setMessageFormat("InvocationTargetException - while trying to execute default constructor on " + callbackClass.getSimpleName() + " class \"" + httpClassCallback.getCallbackClass() + "\"")
                    .setThrowable(e)
            );
        }
        return null;
    }

    private HttpForwardActionResult invokeCallbackMethod(HttpClassCallback httpClassCallback, HttpRequest httpRequest) {
        if (httpRequest != null) {
            Class<?> callbackClass = loadCallbackClass(httpClassCallback, httpRequest);
            ExpectationForwardCallback expectationForwardCallback = instantiateCallback(callbackClass, httpClassCallback, ExpectationForwardCallback.class, httpRequest);
            ExpectationForwardAndResponseCallback expectationForwardResponseCallback = instantiateCallback(callbackClass, httpClassCallback, ExpectationForwardAndResponseCallback.class, httpRequest);
            if (expectationForwardCallback != null || expectationForwardResponseCallback != null) {
                try {
                    HttpRequest request = expectationForwardCallback != null ? expectationForwardCallback.handle(httpRequest) : httpRequest;
                    return sendRequest(httpRequest, request, null, response -> {
                        try {
                            return expectationForwardResponseCallback != null ? expectationForwardResponseCallback.handle(request, response) : response;
                        } catch (Throwable throwable) {
                            logRepeatedFailure("response callback ",
                                new LogEntry()
                                    .setLogLevel(Level.ERROR)
                                    .setHttpRequest(httpRequest)
                                    .setMessageFormat(httpClassCallback.getCallbackClass() + " throw exception while executing handle callback method - " + throwable.getMessage())
                                    .setThrowable(throwable)
                            );
                            return response;
                        }
                    });
                } catch (Throwable throwable) {
                    logRepeatedFailure(
                        new LogEntry()
                            .setLogLevel(Level.ERROR)
                            .setHttpRequest(httpRequest)
                            .setCorrelationId(httpRequest.getLogCorrelationId())
                            .setMessageFormat(httpClassCallback.getCallbackClass() + " throw exception while executing handle callback method - " + throwable.getMessage())
                            .setThrowable(throwable)
                    );
                    return answeredWith(httpRequest, CallbackFailure.callbackThrew(httpClassCallback, httpRequest));
                }
            } else {
                return answeredWith(httpRequest, CallbackFailure.classNotUsable(httpClassCallback, httpRequest));
            }
        } else {
            return badGatewayFuture(null);
        }
    }

    @Override
    protected String actionName() {
        return "forward class callback action";
    }
}
