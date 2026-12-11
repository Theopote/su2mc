# frozen_string_literal: true
# Copyright (c) 2026 SU2MC Contributors
# MIT License - see LICENSE file for details
require 'sketchup.rb'
require 'extensions.rb'

unless file_loaded?(__FILE__)
  extension = SketchupExtension.new('SU2MC', 'su2mc/main')
  extension.description = '将选定的组或组件增量同步到 Minecraft 本机世界。'
  extension.version = '0.10.34'
  extension.creator = 'SU2MC'
  Sketchup.register_extension(extension, true)
  file_loaded(__FILE__)
end

