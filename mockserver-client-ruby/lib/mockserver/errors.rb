# frozen_string_literal: true

require 'json'

module MockServer
  # Base error class for all MockServer client errors.
  class Error < StandardError; end

  # Raised when the client cannot connect to the MockServer instance.
  class ConnectionError < Error; end

  # An error answer from MockServer: the request reached it and was refused,
  # or failed inside it. The message is the server's own text, unchanged: the
  # +text+ of its error JSON (or an older server's JSON +message+ or +error+),
  # else the body as sent (an older server answers in text), else
  # "HTTP <status>". +kind+, +problems+ and +fix+ come from the error JSON and
  # are nil, [] and nil for any other body. Match on +kind+ and +status+, not
  # on the wording.
  class ServerError < Error
    # The message and +body+ are each cut to this many characters, with a
    # "[truncated by the client]" line appended.
    MAX_ERROR_BODY = 1_048_576
    TRUNCATED = "\n[truncated by the client]"
    private_constant :TRUNCATED

    attr_reader :status, :kind, :problems, :fix, :body

    def initialize(message = nil, status: nil, kind: nil, problems: nil, fix: nil, body: nil)
      super(message)
      @status = status
      @kind = kind
      @problems = problems || []
      @fix = fix
      @body = body
    end

    # The error for an answer with this status and body.
    def self.from_response(status, body)
      body = utf8(body)
      parsed = error_json(body)
      problems = parsed && parsed['problems'].is_a?(Array) ? parsed['problems'].select { |p| p.is_a?(Hash) } : []
      new(capped(server_text(status, body, parsed)),
          status: status,
          kind: string_field(parsed, 'kind'),
          problems: problems,
          fix: string_field(parsed, 'fix'),
          body: capped(body))
    end

    # Net::HTTP hands over the body as bytes; read it as UTF-8, replacing invalid bytes, so the cap counts and
    # cuts characters, never half of one.
    def self.utf8(value)
      return +'' if value.nil?

      value.dup.force_encoding(Encoding::UTF_8).scrub
    end
    private_class_method :utf8

    def self.capped(value)
      value.length <= MAX_ERROR_BODY ? value : value[0, MAX_ERROR_BODY] + TRUNCATED
    end
    private_class_method :capped

    def self.error_json(body)
      return nil unless body.is_a?(String) && body.strip.start_with?('{')

      parsed = JSON.parse(body)
      parsed.is_a?(Hash) ? parsed : nil
    rescue JSON::ParserError
      nil
    end
    private_class_method :error_json

    def self.string_field(parsed, field)
      parsed && parsed[field].is_a?(String) ? parsed[field] : nil
    end
    private_class_method :string_field

    def self.server_text(status, body, parsed)
      %w[text message error].each do |field|
        value = string_field(parsed, field)
        return value if value
      end
      body.nil? || body.empty? ? "HTTP #{status}" : body
    end
    private_class_method :server_text
  end

  # Raised when a verification fails (HTTP 406); the message is the server's whole report.
  class VerificationError < ServerError; end

  # Raised when a WebSocket callback produces an invalid result.
  class CallbackError < Error; end

  # Raised for WebSocket protocol-level errors (connection, registration, etc.).
  class WebSocketError < Error; end
end
