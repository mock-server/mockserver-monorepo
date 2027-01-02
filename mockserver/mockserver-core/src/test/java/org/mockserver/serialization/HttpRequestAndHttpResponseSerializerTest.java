package org.mockserver.serialization;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.ExpectedException;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.*;
import org.mockserver.serialization.model.*;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.jsonschema.JsonSchemaHttpRequestAndHttpResponseValidator;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import static org.mockito.Mockito.*;
import static org.mockito.MockitoAnnotations.openMocks;
import static org.mockserver.model.Cookie.cookie;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.NottableString.string;
import static org.mockserver.model.Parameter.param;
import static org.mockserver.model.StringBody.exact;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * @author jamesdbloom
 */
public class HttpRequestAndHttpResponseSerializerTest {

    private final HttpRequestAndHttpResponse fullHttpRequestAndHttpResponse =
        new HttpRequestAndHttpResponse()
            .withHttpRequest(
                new HttpRequest()
                    .withMethod("GET")
                    .withPath("somepath")
                    .withPathParameters(
                        new Parameter("pathParameterNameOne", "pathParameterValueOne_One", "pathParameterValueOne_Two"),
                        new Parameter("pathParameterNameTwo", "pathParameterValueTwo_One")
                    )
                    .withQueryStringParameters(
                        new Parameter("queryStringParameterNameOne", "queryStringParameterValueOne_One", "queryStringParameterValueOne_Two"),
                        new Parameter("queryStringParameterNameTwo", "queryStringParameterValueTwo_One")
                    )
                    .withBody(new StringBody("someBody"))
                    .withHeaders(new Header("headerName", "headerValue"))
                    .withCookies(new Cookie("cookieName", "cookieValue"))
                    .withSecure(true)
                    .withKeepAlive(true)
                    .withProtocol(Protocol.HTTP_2)
                    .withSocketAddress("someHost", 1234, SocketAddress.Scheme.HTTPS)
            )
            .withHttpResponse(
                new HttpResponse()
                    .withStatusCode(123)
                    .withReasonPhrase("randomPhrase")
                    .withBody(exact("somebody"))
                    .withHeaders(header("headerName", "headerValue"))
                    .withCookies(cookie("cookieName", "cookieValue"))
                    .withDelay(new Delay(TimeUnit.MICROSECONDS, 3))
            );
    private final HttpRequestAndHttpResponseDTO fullHttpRequestAndHttpResponseDTO =
        new HttpRequestAndHttpResponseDTO()
            .setHttpRequest(
                new HttpRequestDTO()
                    .setMethod(string("GET"))
                    .setPath(string("somepath"))
                    .setPathParameters(new Parameters().withEntries(
                        param("pathParameterNameOne", "pathParameterValueOne_One", "pathParameterValueOne_Two"),
                        param("pathParameterNameTwo", "pathParameterValueTwo_One")
                    ))
                    .setQueryStringParameters(new Parameters().withEntries(
                        param("queryStringParameterNameOne", "queryStringParameterValueOne_One", "queryStringParameterValueOne_Two"),
                        param("queryStringParameterNameTwo", "queryStringParameterValueTwo_One")
                    ))
                    .setBody(new StringBodyDTO(exact("someBody")))
                    .setHeaders(new Headers().withEntries(
                        header("headerName", "headerValue")
                    ))
                    .setCookies(new Cookies().withEntries(
                        cookie("cookieName", "cookieValue")
                    ))
                    .setSecure(true)
                    .setKeepAlive(true)
                    .setProtocol(Protocol.HTTP_2)
                    .setSocketAddress(new SocketAddress()
                        .withHost("someHost")
                        .withPort(1234)
                        .withScheme(SocketAddress.Scheme.HTTPS)
                    )
            )
            .setHttpResponse(
                new HttpResponseDTO()
                    .setStatusCode(123)
                    .setReasonPhrase("randomPhrase")
                    .setBody(BodyWithContentTypeDTO.createWithContentTypeDTO(exact("somebody")))
                    .setHeaders(new Headers().withEntries(
                        header("headerName", "headerValue")
                    ))
                    .setCookies(new Cookies().withEntries(
                        cookie("cookieName", "cookieValue")
                    ))
                    .setDelay(new DelayDTO(new Delay(TimeUnit.MICROSECONDS, 3)))
            );

    @Rule
    public ExpectedException thrown = ExpectedException.none();
    @Mock
    private ObjectMapper objectMapper;
    @Mock
    private ObjectWriter objectWriter;
    @Mock
    private JsonSchemaHttpRequestAndHttpResponseValidator jsonSchemaHttpRequestAndHttpResponseValidator;
    @InjectMocks
    private HttpRequestAndHttpResponseSerializer httpRequestAndHttpResponseSerializer;

    @Before
    public void setupTestFixture() {
        httpRequestAndHttpResponseSerializer = spy(new HttpRequestAndHttpResponseSerializer(new MockServerLogger()));

        openMocks(this);
    }

    @Test
    public void deserialize() throws IOException {
        // given
        when(jsonSchemaHttpRequestAndHttpResponseValidator.reportWithoutThrowing(eq("requestBytes"), any())).thenReturn(SchemaProblemReport.valid());
        when(objectMapper.readValue(eq("requestBytes"), same(HttpRequestAndHttpResponseDTO.class))).thenReturn(fullHttpRequestAndHttpResponseDTO);

        // when
        HttpRequestAndHttpResponse httpRequestAndHttpResponse = httpRequestAndHttpResponseSerializer.deserialize("requestBytes");

        // then
        assertThat( httpRequestAndHttpResponse, is(fullHttpRequestAndHttpResponse));
    }

    @Test
    public void serialize() throws IOException {
        // when
        httpRequestAndHttpResponseSerializer.serialize(fullHttpRequestAndHttpResponse);

        // then
        verify(objectWriter).writeValueAsString(fullHttpRequestAndHttpResponseDTO);
    }

    @Test
    @SuppressWarnings("RedundantArrayCreation")
    public void shouldSerializeArray() throws IOException {
        // when
        httpRequestAndHttpResponseSerializer.serialize(new HttpRequestAndHttpResponse[]{fullHttpRequestAndHttpResponse, fullHttpRequestAndHttpResponse});

        // then
        verify(objectWriter).writeValueAsString(new HttpRequestAndHttpResponseDTO[]{fullHttpRequestAndHttpResponseDTO, fullHttpRequestAndHttpResponseDTO});
    }

}
