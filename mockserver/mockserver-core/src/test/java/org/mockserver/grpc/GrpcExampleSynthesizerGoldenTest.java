package org.mockserver.grpc;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.google.protobuf.TypeRegistry;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * Differential check that bounding synthesis did not change any example a real descriptor produces:
 * {@code grpc/synthesis-golden.json} holds the output of the synthesizer as it was before it had a
 * budget, for every message type of the committed fixtures and of protobuf's own
 * {@code descriptor}, {@code api}, {@code type} and {@code struct} protos, frozen in
 * {@code grpc/protobuf_protos.dsc} (repeated, recursive,
 * map, oneof and enum fields, and the well-known types).
 */
public class GrpcExampleSynthesizerGoldenTest {

    @Test
    public void shouldSynthesizeTheSameExamplesAsBeforeTheBudget() throws Exception {
        Map<String, String> golden = new ObjectMapper().readValue(
            Paths.get("src/test/resources/grpc/synthesis-golden.json").toFile(),
            new TypeReference<TreeMap<String, String>>() {
            });

        Map<String, String> actual = new TreeMap<>();
        GrpcExampleSynthesizer synthesizer = new GrpcExampleSynthesizer();
        for (Descriptors.FileDescriptor file : files()) {
            TypeRegistry.Builder registry = TypeRegistry.newBuilder().add(file.getMessageTypes());
            for (Descriptors.FileDescriptor dependency : file.getDependencies()) {
                registry.add(dependency.getMessageTypes());
            }
            GrpcJsonMessageConverter converter = new GrpcJsonMessageConverter(registry.build());
            List<Descriptors.Descriptor> types = new ArrayList<>();
            for (Descriptors.Descriptor type : file.getMessageTypes()) {
                collect(type, types);
            }
            for (Descriptors.Descriptor type : types) {
                actual.put(type.getFullName(), synthesizer.synthesizeJson(type, converter));
            }
        }

        assertThat(actual.keySet(), is(golden.keySet()));
        for (Map.Entry<String, String> entry : golden.entrySet()) {
            assertThat(entry.getKey(), actual.get(entry.getKey()), is(entry.getValue()));
        }
    }

    private static List<Descriptors.FileDescriptor> files() throws Exception {
        List<Descriptors.FileDescriptor> files = new ArrayList<>();
        for (String descriptorSet : new String[]{"greeting.dsc", "catalog.dsc", "orders.dsc"}) {
            GrpcProtoDescriptorStore store = new GrpcProtoDescriptorStore(new MockServerLogger());
            store.loadDescriptorSetFromPath(Paths.get("src/test/resources/grpc/" + descriptorSet));
            for (Descriptors.ServiceDescriptor service : store.getAllServices().values()) {
                if (!files.contains(service.getFile())) {
                    files.add(service.getFile());
                }
            }
        }
        Map<String, Descriptors.FileDescriptor> protobufProtos = protobufProtos();
        for (String name : new String[]{"descriptor.proto", "api.proto", "type.proto", "struct.proto"}) {
            files.add(protobufProtos.get("google/protobuf/" + name));
        }
        return files;
    }

    /**
     * A frozen copy of protobuf's own protos, so a protobuf-java upgrade that adds fields to them
     * does not change the expected examples.
     */
    private static Map<String, Descriptors.FileDescriptor> protobufProtos() throws Exception {
        DescriptorProtos.FileDescriptorSet set = DescriptorProtos.FileDescriptorSet.parseFrom(
            Files.readAllBytes(Paths.get("src/test/resources/grpc/protobuf_protos.dsc")));
        Map<String, Descriptors.FileDescriptor> built = new HashMap<>();
        // the set lists each file after its dependencies
        for (DescriptorProtos.FileDescriptorProto proto : set.getFileList()) {
            List<Descriptors.FileDescriptor> dependencies = new ArrayList<>();
            for (String dependency : proto.getDependencyList()) {
                dependencies.add(built.get(dependency));
            }
            built.put(proto.getName(), Descriptors.FileDescriptor.buildFrom(proto, dependencies.toArray(new Descriptors.FileDescriptor[0])));
        }
        return built;
    }

    private static void collect(Descriptors.Descriptor type, List<Descriptors.Descriptor> types) {
        if (type.getOptions().getMapEntry()) {
            return;
        }
        types.add(type);
        for (Descriptors.Descriptor nested : type.getNestedTypes()) {
            collect(nested, types);
        }
    }
}
