# frozen_string_literal: true
# Run with -RubyStartup against the disposable toolbar-model.skp only.
require 'sketchup.rb'
require 'json'
require 'fileutils'
UI.start_timer(2, false) do
  root = File.expand_path('..', __dir__)
  output = File.join(root, '.su2mc', 'sketchup-smoke', 'toolbar-result.json')
  checks = []
  begin
    expected = File.join(root, '.su2mc', 'sketchup-smoke', 'toolbar-model.skp')
    raise 'Disposable model required' unless File.expand_path(Sketchup.active_model.path) == expected
    load File.join(root, 'su-plugin', 'su2mc', 'main.rb')
    commands = SU2MC.instance_variable_get(:@commands)
    auto = SU2MC.instance_variable_get(:@auto_command)
    raise 'Duplicate icons' if commands.fetch('connect').small_icon == commands.fetch('sync').small_icon
    checks << 'distinct connection and sync icons'
    raise 'Initial state' unless auto.small_icon.end_with?('auto_off.svg') && auto.get_validation_proc.call == MF_UNCHECKED
    checks << 'initial gray/off state'
    auto.proc.call
    raise 'Enabled state' unless auto.small_icon.end_with?('auto_on.svg') && auto.get_validation_proc.call == MF_CHECKED && auto.tooltip.include?('已开启')
    checks << 'command enables icon, tooltip and native check without panel'
    auto.proc.call
    raise 'Disabled state' unless auto.small_icon.end_with?('auto_off.svg') && auto.get_validation_proc.call == MF_UNCHECKED && auto.tooltip.include?('已关闭')
    checks << 'command disables icon, tooltip and native check'
    SU2MC.instance_variable_set(:@auto, true)
    SU2MC.refresh
    SU2MC.instance_variable_set(:@auto, false)
    SU2MC.report('Test automatic shutdown')
    raise 'Shutdown state' unless auto.small_icon.end_with?('auto_off.svg')
    checks << 'automatic shutdown refreshes toolbar'
    result = { ok: true, checks: checks, sketchup: Sketchup.version }
  rescue StandardError => error
    result = { ok: false, checks: checks, error: error.message, backtrace: error.backtrace }
  ensure
    SU2MC.instance_variable_set(:@auto, false) if defined?(SU2MC)
    SU2MC.instance_variable_set(:@connection_wanted, false) if defined?(SU2MC)
    FileUtils.mkdir_p(File.dirname(output))
    File.write(output, JSON.pretty_generate(result))
  end
end
