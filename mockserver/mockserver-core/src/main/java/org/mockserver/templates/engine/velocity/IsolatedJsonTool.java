package org.mockserver.templates.engine.velocity;

import org.apache.velocity.tools.config.DefaultKey;
import org.apache.velocity.tools.generic.JsonTool;

import java.io.Reader;

/**
 * The {@code $json} tool while {@code controlPlaneNamespaceMapping} is set: it parses JSON text as {@link JsonTool}
 * does, but every method that reads a file, a classpath resource or a URL throws, so a template cannot read the
 * server's files or reach another host through it, whoever created the template.
 */
@DefaultKey("json")
public class IsolatedJsonTool extends JsonTool {

    private static final long serialVersionUID = 1L;

    static UnsupportedOperationException refused(String tool, String method) {
        return new UnsupportedOperationException("$" + tool + "." + method + " is not available while controlPlaneNamespaceMapping is set, because it reads a server file, classpath resource or URL; use $" + tool + ".parse");
    }

    @Override
    public JsonTool read(String resource) {
        throw refused("json", "read");
    }

    @Override
    public JsonTool fetch(String url) {
        throw refused("json", "fetch");
    }

    @Override
    public String acquireString(String url) {
        throw refused("json", "acquireString");
    }

    @Override
    public Reader acquireReader(String url) {
        throw refused("json", "acquireReader");
    }

    @Override
    public String getResourceString(String resource) {
        throw refused("json", "getResourceString");
    }

    @Override
    public Reader getResourceReader(String resource) {
        throw refused("json", "getResourceReader");
    }

    /**
     * Safe mode stays on: the tool configuration sets it once, and a template may not turn it off.
     */
    @Override
    public void setSafeMode(boolean safe) {
        if (!safe) {
            throw refused("json", "setSafeMode");
        }
        super.setSafeMode(true);
    }
}
