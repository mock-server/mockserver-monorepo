package org.mockserver.grpc;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.google.protobuf.TypeRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class GrpcProtoDescriptorStore {

    private final MockServerLogger mockServerLogger;
    private final Configuration configuration;
    private final ConcurrentHashMap<String, Descriptors.ServiceDescriptor> services = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Descriptors.FileDescriptor> fileDescriptors = new ConcurrentHashMap<>();
    // guarded by this: the length of each loaded file's longest import chain
    private final Map<String, Integer> importDepths = new HashMap<>();
    private final GrpcExampleSynthesizer exampleSynthesizer = new GrpcExampleSynthesizer();
    private volatile GrpcJsonMessageConverter converter;

    public GrpcProtoDescriptorStore(MockServerLogger mockServerLogger) {
        this(mockServerLogger, null);
    }

    /**
     * @param configuration the server's configuration, which the converter reads its
     *                      {@link GrpcConversionBudget} from, or {@code null} for the static properties
     */
    public GrpcProtoDescriptorStore(MockServerLogger mockServerLogger, Configuration configuration) {
        this.mockServerLogger = mockServerLogger;
        this.configuration = configuration;
        rebuildConverter();
    }

    public void loadDescriptorSet(byte[] descriptorSetBytes) {
        try {
            DescriptorProtos.FileDescriptorSet fileDescriptorSet =
                DescriptorProtos.FileDescriptorSet.parseFrom(descriptorSetBytes);
            loadFileDescriptorSet(fileDescriptorSet);
        } catch (GrpcDescriptorValidationException e) {
            throw e;
        } catch (Exception e) {
            throw new GrpcException("Failed to load proto descriptor set", e);
        }
    }

    public void loadDescriptorSetFromPath(Path path) {
        try (InputStream is = Files.newInputStream(path)) {
            DescriptorProtos.FileDescriptorSet fileDescriptorSet =
                DescriptorProtos.FileDescriptorSet.parseFrom(is);
            loadFileDescriptorSet(fileDescriptorSet);
        } catch (GrpcDescriptorValidationException e) {
            throw e;
        } catch (Exception e) {
            throw new GrpcException("Failed to load proto descriptor set from " + path, e);
        }
    }

    public void loadDescriptorDirectory(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.{dsc,desc}")) {
            for (Path entry : stream) {
                try {
                    loadDescriptorSetFromPath(entry);
                } catch (Exception e) {
                    if (mockServerLogger.isEnabledForInstance(org.slf4j.event.Level.WARN)) {
                        mockServerLogger.logEvent(
                            new org.mockserver.log.model.LogEntry()
                                .setType(org.mockserver.log.model.LogEntry.LogMessageType.WARN)
                                // setType alone does NOT raise the level: LogEntry.logLevel defaults to
                                // INFO and MockServerLogger gates on getLogLevel(), so without this the
                                // WARN is silent at global log level WARN/ERROR — exactly when the
                                // fail-safe most needs to be diagnosable.
                                .setLogLevel(org.slf4j.event.Level.WARN)
                                .setMessageFormat("failed to load gRPC descriptor from {}:{}")
                                .setArguments(entry, e.getMessage())
                        );
                    }
                }
            }
        } catch (IOException e) {
            throw new GrpcException("Failed to scan descriptor directory " + directory, e);
        }
    }

    /**
     * Resolves every file of the set, validates the new ones with {@link GrpcDescriptorValidator}, and only then
     * registers them, so a set that fails to resolve or validate loads nothing.
     */
    private synchronized void loadFileDescriptorSet(DescriptorProtos.FileDescriptorSet fileDescriptorSet) {
        Map<String, DescriptorProtos.FileDescriptorProto> protoByName = new LinkedHashMap<>();
        for (DescriptorProtos.FileDescriptorProto proto : fileDescriptorSet.getFileList()) {
            protoByName.put(proto.getName(), proto);
        }

        Map<String, Integer> depthByName = new HashMap<>();
        Map<String, Descriptors.FileDescriptor> resolved = new LinkedHashMap<>();
        for (DescriptorProtos.FileDescriptorProto proto : importOrder(fileDescriptorSet, protoByName, depthByName)) {
            resolve(proto, protoByName, resolved);
        }
        GrpcDescriptorValidator.validate(resolved.values());

        for (Map.Entry<String, Descriptors.FileDescriptor> entry : resolved.entrySet()) {
            fileDescriptors.put(entry.getKey(), entry.getValue());
            for (Descriptors.ServiceDescriptor service : entry.getValue().getServices()) {
                services.put(service.getFullName(), service);
            }
        }
        importDepths.putAll(depthByName);

        rebuildConverter();
    }

    /**
     * The set's files that are not loaded yet, each after the files it imports, found without recursion. Refuses an
     * import cycle and an import chain longer than {@link GrpcDescriptorValidator#MAX_IMPORT_DEPTH}.
     */
    private List<DescriptorProtos.FileDescriptorProto> importOrder(
        DescriptorProtos.FileDescriptorSet fileDescriptorSet,
        Map<String, DescriptorProtos.FileDescriptorProto> protoByName,
        Map<String, Integer> depthByName
    ) {
        List<DescriptorProtos.FileDescriptorProto> order = new ArrayList<>();
        Set<String> onPath = new HashSet<>();
        Deque<DescriptorProtos.FileDescriptorProto> path = new ArrayDeque<>();
        Deque<Integer> nextDependency = new ArrayDeque<>();
        for (DescriptorProtos.FileDescriptorProto root : fileDescriptorSet.getFileList()) {
            if (isLoadedOrOrdered(root.getName(), depthByName)) {
                continue;
            }
            path.push(root);
            nextDependency.push(0);
            onPath.add(root.getName());
            while (!path.isEmpty()) {
                DescriptorProtos.FileDescriptorProto file = path.peek();
                int index = nextDependency.pop();
                if (index < file.getDependencyCount()) {
                    nextDependency.push(index + 1);
                    DescriptorProtos.FileDescriptorProto dependency = protoByName.get(file.getDependency(index));
                    if (dependency == null || isLoadedOrOrdered(dependency.getName(), depthByName)) {
                        continue;
                    }
                    if (!onPath.add(dependency.getName())) {
                        throw new GrpcDescriptorValidationException("invalid gRPC descriptor: file '" + dependency.getName() + "' imports itself through its dependencies");
                    }
                    if (path.size() >= GrpcDescriptorValidator.MAX_IMPORT_DEPTH) {
                        throw importChainTooLong(root.getName());
                    }
                    path.push(dependency);
                    nextDependency.push(0);
                } else {
                    path.pop();
                    onPath.remove(file.getName());
                    int depth = 1;
                    for (String dependencyName : file.getDependencyList()) {
                        depth = Math.max(depth, 1 + dependencyDepth(dependencyName, protoByName, depthByName));
                    }
                    if (depth > GrpcDescriptorValidator.MAX_IMPORT_DEPTH) {
                        throw importChainTooLong(file.getName());
                    }
                    depthByName.put(file.getName(), depth);
                    order.add(file);
                }
            }
        }
        return order;
    }

    private int dependencyDepth(String name, Map<String, DescriptorProtos.FileDescriptorProto> protoByName, Map<String, Integer> depthByName) {
        Integer depth = depthByName.get(name);
        if (depth != null) {
            return depth;
        }
        return protoByName.containsKey(name) ? importDepths.getOrDefault(name, 1) : 0;
    }

    private boolean isLoadedOrOrdered(String name, Map<String, Integer> depthByName) {
        return fileDescriptors.containsKey(name) || depthByName.containsKey(name);
    }

    private static GrpcDescriptorValidationException importChainTooLong(String name) {
        return new GrpcDescriptorValidationException("invalid gRPC descriptor: file '" + name + "' has a chain of imports longer than the "
            + GrpcDescriptorValidator.MAX_IMPORT_DEPTH + " files allowed");
    }

    private Descriptors.FileDescriptor resolve(
        DescriptorProtos.FileDescriptorProto proto,
        Map<String, DescriptorProtos.FileDescriptorProto> protoByName,
        Map<String, Descriptors.FileDescriptor> resolved
    ) {
        String name = proto.getName();
        List<Descriptors.FileDescriptor> dependencies = new ArrayList<>();
        for (String depName : proto.getDependencyList()) {
            DescriptorProtos.FileDescriptorProto depProto = protoByName.get(depName);
            if (depProto != null) {
                Descriptors.FileDescriptor dependency = fileDescriptors.get(depProto.getName());
                dependencies.add(dependency != null ? dependency : resolved.get(depProto.getName()));
            }
        }

        try {
            Descriptors.FileDescriptor fileDescriptor = Descriptors.FileDescriptor.buildFrom(
                proto, dependencies.toArray(new Descriptors.FileDescriptor[0])
            );
            resolved.put(name, fileDescriptor);
            return fileDescriptor;
        } catch (Descriptors.DescriptorValidationException e) {
            throw new GrpcException("Failed to resolve proto file descriptor: " + name, e);
        }
    }

    private void rebuildConverter() {
        TypeRegistry.Builder registryBuilder = TypeRegistry.newBuilder();
        List<Descriptors.FileDescriptor> registeredFiles = new ArrayList<>();
        for (Descriptors.FileDescriptor fd : fileDescriptors.values()) {
            registryBuilder.add(fd.getMessageTypes());
            if (!fd.getMessageTypes().isEmpty()) {
                registeredFiles.add(fd);
            }
        }
        converter = new GrpcJsonMessageConverter(registryBuilder.build(), registeredFiles, configuration, mockServerLogger);
    }

    public Descriptors.ServiceDescriptor getService(String fullName) {
        return services.get(fullName);
    }

    public Descriptors.MethodDescriptor getMethod(String serviceName, String methodName) {
        Descriptors.ServiceDescriptor service = services.get(serviceName);
        if (service == null) {
            return null;
        }
        return service.findMethodByName(methodName);
    }

    public Map<String, Descriptors.ServiceDescriptor> getAllServices() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(services));
    }

    /**
     * The logger this store was constructed with, so the stateless translators that take a store
     * (for example {@link GrpcForwardTranslator}) can report a fail-safe fallback instead of
     * swallowing it silently.
     */
    public MockServerLogger getMockServerLogger() {
        return mockServerLogger;
    }

    public GrpcJsonMessageConverter getConverter() {
        return converter;
    }

    public GrpcExampleSynthesizer getExampleSynthesizer() {
        return exampleSynthesizer;
    }

    /**
     * Synthesize a schema-valid protobuf-JSON example for the output (response) message of
     * the supplied service/method, using the loaded descriptors. Returns {@code null} when
     * the method is unknown, so the caller can fall back to existing behaviour.
     *
     * <p>This backs the "no hand-authored body" path: a matched gRPC expectation whose
     * response has no explicit body can return this synthesized message instead of an empty
     * response.
     */
    public String synthesizeResponseJson(String serviceName, String methodName) {
        Descriptors.MethodDescriptor method = getMethod(serviceName, methodName);
        if (method == null) {
            return null;
        }
        return exampleSynthesizer.synthesizeJson(method.getOutputType(), converter);
    }

    public boolean hasServices() {
        return !services.isEmpty();
    }

    public void removeService(String fullName) {
        services.remove(fullName);
    }

    public synchronized void reset() {
        services.clear();
        fileDescriptors.clear();
        importDepths.clear();
        rebuildConverter();
    }
}
