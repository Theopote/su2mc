# frozen_string_literal: true
# Copyright (c) 2026 SU2MC Contributors
# MIT License - see LICENSE file for details
require 'sketchup.rb'
require 'extensions.rb'

unless file_loaded?(__FILE__)
  # Subclass so uninstall can stop timers/observers before RBZ files are removed.
  extension_class = Class.new(SketchupExtension) do
    def mark_as_uninstalled
      begin
        if defined?(::SU2MC) && ::SU2MC.respond_to?(:shutdown!)
          ::SU2MC.shutdown!
        end
      rescue StandardError
      end
      super
    end
  end
  extension = extension_class.new('SU2MC', 'su2mc/main')
  extension.description = '将选定的组或组件增量同步到 Minecraft 本机世界。'
  extension.version = '0.10.78'
  extension.creator = 'SU2MC'
  Sketchup.register_extension(extension, true)
  file_loaded(__FILE__)
end
