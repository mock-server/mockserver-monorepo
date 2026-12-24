package org.mockserver.grpc;

/**
 * A descriptor set that resolved but breaks a rule {@link GrpcDescriptorValidator} enforces at load time. The message
 * names the offending type and the rule, so the caller can correct the descriptor set.
 */
public class GrpcDescriptorValidationException extends GrpcException {

    public GrpcDescriptorValidationException(String message) {
        super(message, GrpcStatusMapper.GrpcStatusCode.INVALID_ARGUMENT);
    }
}
