# frozen_string_literal: true

module MockServer
  # @api private
  # Keeps the keys a model's from_hash did not read and sends them back from to_h. The server,
  # not the client, decides whether a field is allowed, so a key the model does not know (a typo
  # such as "paht", or a field from a newer server) must reach the server as written.
  module UnknownFields
    IVAR = :@mockserver_unknown_fields

    # A copy of the caller's hash that notes which keys were read. Any method that hands out
    # the keys or the whole hash (each, keys, map, dup, ==, inspect, to_json, ...) counts as
    # reading every key, so a field is kept only when no code could have seen it.
    class ReadTrackingHash < Hash
      KEY_READS = %i[[] fetch key? has_key? include? member? dig delete store []= assoc].freeze
      MULTI_KEY_READS = %i[values_at fetch_values].freeze
      HARMLESS = %i[size length empty? class is_a? kind_of? instance_of? respond_to? nil? object_id
                    equal? frozen? itself singleton_class default default_proc compare_by_identity?].freeze

      def self.track(hash)
        tracker = self[hash]
        tracker.instance_variable_set(:@read, {})
        tracker.instance_variable_set(:@all_read, false)
        tracker
      end

      def unread
        return {} if @all_read

        result = {}
        Hash.instance_method(:each_pair).bind_call(self) { |k, v| result[k] = v unless @read.key?(k) }
        result
      end

      KEY_READS.each do |name|
        define_method(name) do |key, *args, &block|
          @read[key] = true
          super(key, *args, &block)
        end
      end

      MULTI_KEY_READS.each do |name|
        define_method(name) do |*keys, &block|
          keys.each { |key| @read[key] = true }
          super(*keys, &block)
        end
      end

      (Hash.public_instance_methods - KEY_READS - MULTI_KEY_READS - HARMLESS).each do |name|
        next if name.to_s.start_with?('__') || name.to_s.start_with?('instance_variable') ||
                %i[send public_send method public_method respond_to_missing? define_singleton_method
                   extend freeze tap then yield_self].include?(name)

        define_method(name) do |*args, **kwargs, &block|
          @all_read = true
          super(*args, **kwargs, &block)
        end
      end
    end

    def self.unknown_fields(model)
      fields_of(model).dup
    end

    # @return the fields kept on +model+ (frozen models answer an empty hash when they have none)
    def self.fields_of(model)
      (model.instance_variable_defined?(IVAR) && model.instance_variable_get(IVAR)) || {}
    end

    # Keep +fields+ on +model+ and return it. A frozen model (DateTimeMatcher) cannot take them,
    # so an equal copy that carries them is returned instead.
    def self.keep(model, fields)
      return model if fields.empty?

      if model.frozen?
        model = model.dup
        model.instance_variable_set(IVAR, fields)
        return model.freeze
      end
      model.instance_variable_set(IVAR, fields)
      model
    end

    def self.copy(source, target)
      keep(target, fields_of(source).dup)
    end

    # Prepended to each model's singleton class: run from_hash against a tracking copy and keep
    # what it left unread. A hash an outer from_hash is already tracking is passed straight on,
    # so only the outermost reader of a hash records what is left over, on the model it returns.
    module TrackingFromHash
      def from_hash(data)
        return super if !data.is_a?(Hash) || data.is_a?(ReadTrackingHash)

        tracker = ReadTrackingHash.track(data)
        result = super(tracker)
        return result unless result.class.include?(WritingToH)

        UnknownFields.keep(result, tracker.unread)
      end
    end

    # Prepended to each model class: add the kept keys to to_h, never replacing a key the model writes.
    module WritingToH
      def to_h(*args, &block)
        result = super
        fields = UnknownFields.fields_of(self)
        return result if fields.empty? || !result.is_a?(Hash)

        result = result.dup
        fields.each { |key, value| result[key] = value unless result.key?(key) }
        result
      end
    end

    def self.preserve(namespace)
      namespace.constants.map { |name| namespace.const_get(name) }.each do |model|
        next unless model.is_a?(Class) && model.respond_to?(:from_hash) && model.method_defined?(:to_h)
        next if model.include?(WritingToH)

        model.prepend(WritingToH)
        model.singleton_class.prepend(TrackingFromHash)
      end
    end
  end
end
