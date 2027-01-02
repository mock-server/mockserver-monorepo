package org.mockserver.error;

import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.BeanDeserializerBase;
import com.fasterxml.jackson.databind.deser.DefaultDeserializationContext;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import org.junit.Test;
import org.mockserver.model.CrudExpectationsDefinition;
import org.mockserver.model.PortBinding;
import org.mockserver.model.PreemptionRequest;
import org.mockserver.oidc.OidcProviderConfiguration;
import org.mockserver.saml.SamlProviderConfiguration;
import org.mockserver.scim.ScimProviderConfiguration;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.model.ConfigurationDTO;
import org.mockserver.validator.SchemaProblem;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;

/**
 * Every field spelling that the old parser ({@code objectMapper.readValue(body, type)}) read is still read, and only
 * the spellings it ignored are refused, for each type the control plane now reads with {@link RequestErrors#read}.
 */
public class RequestErrorsFieldSpellingTest {

    private static final Class<?>[] TYPES = {
        ConfigurationDTO.class, PortBinding.class, OidcProviderConfiguration.class, SamlProviderConfiguration.class,
        ScimProviderConfiguration.class, CrudExpectationsDefinition.class, PreemptionRequest.class
    };

    @Test
    public void shouldReadEverySpellingTheOldParserReadAndRefuseOnlyThoseItIgnored() throws Exception {
        int accepted = 0;
        int refused = 0;
        for (Class<?> type : TYPES) {
            ObjectMapper mapper = ObjectMapperFactory.createObjectMapper();
            for (String name : names(mapper, type)) {
                for (String spelling : spellings(name)) {
                    String body = "{\"" + spelling + "\": null}";
                    Set<String> ignoredBefore = ignoredByOldParser(type, body);
                    if (ignoredBefore == null) {
                        continue;
                    }
                    assertThat(type.getSimpleName() + " " + body, refusedNow(mapper, type, body), is(ignoredBefore));
                    if (ignoredBefore.isEmpty()) {
                        accepted++;
                    } else {
                        refused++;
                    }
                }
            }
        }
        // each type has case variants the old parser read and typos it ignored
        assertThat(accepted > 100 && refused > 100, is(true));
    }

    @Test
    public void shouldApplySettingsNamedInAnotherCase() {
        ObjectMapper mapper = ObjectMapperFactory.createObjectMapper();

        ConfigurationDTO configuration = RequestErrors.read(mapper, "{\"LogLevel\": \"INFO\", \"MAXEXPECTATIONS\": 7}", ConfigurationDTO.class, ErrorKind.INVALID_SETTING, ErrorKind.UNKNOWN_SETTING, "invalid configuration");
        PortBinding portBinding = RequestErrors.read(mapper, "{\"Ports\": [1234]}", PortBinding.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid port binding");

        assertThat(configuration.getLogLevel(), is("INFO"));
        assertThat(configuration.getMaxExpectations(), is(7));
        assertThat(portBinding.getPorts(), contains(1234));
    }

    @Test
    public void shouldRefuseAFieldOfATypeThatIgnoresUnknownFieldsOnlyWhenItWasIgnored() {
        ObjectMapper mapper = ObjectMapperFactory.createObjectMapper();

        OidcProviderConfiguration read = RequestErrors.read(mapper, "{\"ISSUER\": \"https://id.example.com\"}", OidcProviderConfiguration.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid OIDC provider configuration");
        MockServerErrorException refused = assertThrows(MockServerErrorException.class, () ->
            RequestErrors.read(mapper, "{\"issuerr\": \"https://id.example.com\"}", OidcProviderConfiguration.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid OIDC provider configuration"));

        assertThat(read.getIssuer(), is("https://id.example.com"));
        assertThat(refused.getError().getProblems().get(0).getLocation(), is("$.issuerr"));
    }

    private static Set<String> names(ObjectMapper mapper, Class<?> type) {
        BeanDescription description = mapper.getDeserializationConfig().introspect(mapper.constructType(type));
        Set<String> names = new TreeSet<>();
        for (BeanPropertyDefinition property : description.findProperties()) {
            names.add(property.getName());
        }
        names.addAll(description.getIgnoredPropertyNames());
        return names;
    }

    private static Set<String> spellings(String name) {
        Set<String> spellings = new LinkedHashSet<>();
        spellings.add(name);
        spellings.add(name.toUpperCase(Locale.ROOT));
        spellings.add(name.toLowerCase(Locale.ROOT));
        spellings.add(Character.toUpperCase(name.charAt(0)) + name.substring(1));
        spellings.add(name + "Typo");
        spellings.add("x" + name);
        return spellings;
    }

    // the old read's own decision: a top-level name its bean deserializer has no property for is skipped, whatever
    // the spelling rules (case, aliases) by which it finds one; null when the old read refused the body outright
    private static Set<String> ignoredByOldParser(Class<?> type, String body) throws Exception {
        ObjectMapper old = ObjectMapperFactory.createObjectMapper();
        try {
            old.readValue(body, type);
        } catch (Exception refused) {
            return null;
        }
        DefaultDeserializationContext context = ((DefaultDeserializationContext) old.getDeserializationContext()).createInstance(old.getDeserializationConfig(), null, null);
        BeanDeserializerBase deserializer = (BeanDeserializerBase) context.findRootValueDeserializer(old.constructType(type));
        // a name marked @JsonIgnore (such as a derived getter) was skipped as a known name, so it is read as before
        Field ignorable = BeanDeserializerBase.class.getDeclaredField("_ignorableProps");
        ignorable.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<String> ignoredByName = ignorable.get(deserializer) == null ? Collections.emptySet() : (Set<String>) ignorable.get(deserializer);
        Set<String> ignored = new TreeSet<>();
        old.readTree(body).fieldNames().forEachRemaining(name -> {
            if (deserializer.findProperty(name) == null && !ignoredByName.contains(name)) {
                ignored.add(name);
            }
        });
        return ignored;
    }

    @Test
    public void shouldHaveNoFieldsTakenByAnAnySetterOrIgnoredByAClassLevelList() {
        // the old decision above is only the whole of it for types without these
        ObjectMapper mapper = ObjectMapperFactory.createObjectMapper();
        for (Class<?> type : TYPES) {
            BeanDescription description = mapper.getDeserializationConfig().introspect(mapper.constructType(type));
            assertThat(type.getSimpleName(), description.findAnySetterAccessor() == null, is(true));
            com.fasterxml.jackson.annotation.JsonIgnoreProperties.Value ignorals = mapper.getDeserializationConfig().getDefaultPropertyIgnorals(type, description.getClassInfo());
            assertThat(type.getSimpleName(), ignorals == null || ignorals.getIgnored().isEmpty(), is(true));
        }
    }

    private static Set<String> refusedNow(ObjectMapper mapper, Class<?> type, String body) {
        Set<String> refused = new TreeSet<>();
        try {
            RequestErrors.read(mapper, body, type, ErrorKind.INVALID_REQUEST, ErrorKind.UNKNOWN_SETTING, "invalid");
        } catch (MockServerErrorException invalid) {
            List<SchemaProblem> problems = new ArrayList<>(invalid.getError().getProblems());
            for (SchemaProblem problem : problems) {
                if (problem.getKind() == SchemaProblem.Kind.NOT_ALLOWED) {
                    refused.add(problem.getLocation().substring(2));
                }
            }
        }
        return refused;
    }
}
