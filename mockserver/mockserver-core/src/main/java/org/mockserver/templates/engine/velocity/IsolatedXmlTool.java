package org.mockserver.templates.engine.velocity;

import org.apache.velocity.tools.config.DefaultKey;
import org.apache.velocity.tools.generic.XmlTool;

import java.util.Iterator;
import java.util.Map;

/**
 * The {@code $xml} tool while {@code controlPlaneNamespaceMapping} is set: a parse-only wrapper of {@link XmlTool}.
 * <p>
 * A wrapper, not a subclass, because {@link XmlTool} returns a new plain {@link XmlTool} from every navigation method,
 * and a plain one can {@code read} and {@code fetch} again. Every result is wrapped in turn. {@code read},
 * {@code fetch} and {@code node} throw: the DOM node a template would get from {@code node} can load a document from
 * a URL or file through DOM Load and Save.
 */
@DefaultKey("xml")
public class IsolatedXmlTool implements Iterable<IsolatedXmlTool> {

    private final XmlTool delegate;

    public IsolatedXmlTool() {
        this(new XmlTool());
    }

    private IsolatedXmlTool(XmlTool delegate) {
        this.delegate = delegate;
    }

    private static IsolatedXmlTool wrap(XmlTool xmlTool) {
        return xmlTool == null ? null : new IsolatedXmlTool(xmlTool);
    }

    private static Object wrap(Object value) {
        return value instanceof XmlTool xmlTool ? wrap(xmlTool) : value;
    }

    public IsolatedXmlTool parse(String xml) {
        delegate.parse(xml);
        return this;
    }

    public IsolatedXmlTool read(String resource) {
        throw IsolatedJsonTool.refused("xml", "read");
    }

    public IsolatedXmlTool fetch(String url) {
        throw IsolatedJsonTool.refused("xml", "fetch");
    }

    public Object node() {
        throw new UnsupportedOperationException("$xml.node is not available while controlPlaneNamespaceMapping is set, because a DOM node can load another document; use find, attr or getText");
    }

    public Object get(Object o) {
        return wrap(delegate.get(o));
    }

    public IsolatedXmlTool get(Number n) {
        return wrap(delegate.get(n));
    }

    public Object getName() {
        return wrap(delegate.getName());
    }

    public String getNodeName() {
        return delegate.getNodeName();
    }

    public String getPath() {
        return delegate.getPath();
    }

    public String attr(Object o) {
        return delegate.attr(o);
    }

    public Map<String, String> attributes() {
        return delegate.attributes();
    }

    public boolean isEmpty() {
        return delegate.isEmpty();
    }

    public int size() {
        return delegate.size();
    }

    @Override
    public Iterator<IsolatedXmlTool> iterator() {
        Iterator<XmlTool> iterator = delegate.iterator();
        if (iterator == null) {
            return null;
        }
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return iterator.hasNext();
            }

            @Override
            public IsolatedXmlTool next() {
                return wrap(iterator.next());
            }
        };
    }

    public IsolatedXmlTool getFirst() {
        return wrap(delegate.getFirst());
    }

    public IsolatedXmlTool getLast() {
        return wrap(delegate.getLast());
    }

    public IsolatedXmlTool find(Object o) {
        return wrap(delegate.find(o));
    }

    public IsolatedXmlTool find(String xpath) {
        return wrap(delegate.find(xpath));
    }

    public IsolatedXmlTool getParent() {
        return wrap(delegate.getParent());
    }

    public IsolatedXmlTool parents() {
        return wrap(delegate.parents());
    }

    public IsolatedXmlTool children() {
        return wrap(delegate.children());
    }

    public String getText() {
        return delegate.getText();
    }

    @Override
    public String toString() {
        return delegate.toString();
    }
}
