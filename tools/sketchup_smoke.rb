# frozen_string_literal: true
# Run only in a disposable copy of a SketchUp template using -RubyStartup.
require 'sketchup.rb'
require 'json'
require 'fileutils'

module SU2MCSmoke
  ROOT = File.expand_path('..', __dir__)
  OUT = File.join(ROOT, '.su2mc', 'sketchup-smoke')

  def self.run
    FileUtils.mkdir_p(OUT)
    result = { version: Sketchup.version, ruby: RUBY_VERSION, checks: [] }
    model = Sketchup.active_model
    started = false
    begin
      raise 'Use the disposable smoke-model.skp' unless ['smoke-model.skp', 'edit-model.skp'].include?(File.basename(model.path)) && File.dirname(File.expand_path(model.path)) == OUT
      %w[su2mc.rb su2mc/main.rb su2mc/service.rb].each do |path|
        RubyVM::InstructionSequence.compile_file(File.join(ROOT, 'su-plugin', path))
      end
      SU2MC.instance_variable_get(:@dialog)&.close if defined?(SU2MC)
      load File.join(ROOT, 'su-plugin', 'su2mc', 'main.rb')
      result[:checks] << 'Ruby syntax and plugin boot'
      model.start_operation('SU2MC disposable integration check', true)
      started = true
      group = model.entities.add_group
      size = 3000.mm
      face = group.entities.add_face([0,0,0], [size,0,0], [size,size,0], [0,size,0])
      face.reverse! if face.normal.z < 0
      face.pushpull(size)
      snapshots = {}
      capture = lambda do |name, roots|
        meshes = {}; instances = {}
        SU2MC.instance_variable_set(:@face_count, 0)
        fiber = Fiber.new do
          roots.each { |r| SU2MC.collect(r, SU2MC::IDENTITY, [], meshes, instances) if r.valid? }
        end
        fiber.resume while fiber.alive?
        snapshots[name] = { meshes: meshes, instances: instances }
      end
      capture.call('initial', [group])
      raise 'Expected 12 triangles' unless snapshots['initial'][:meshes].values.first['triangles'].length == 12
      result[:checks] << '3m cube / 12 triangles'
      group.transform!(Geom::Transformation.translation([5000.mm, 0, 0]))
      capture.call('moved', [group])
      translation = snapshots['moved'][:instances].values.first['transform'][3]
      raise "Translation wrong: #{translation}" unless (translation - 5.0).abs < 1e-8
      result[:checks] << 'Column-major to row-major and inch-to-meter conversion'
      second = model.entities.add_instance(group.definition, group.transformation)
      capture.call('overlap', [group, second])
      capture.call('remaining', [second])
      raise 'Instances must reuse one mesh' unless snapshots['overlap'][:meshes].length == 1 && snapshots['overlap'][:instances].length == 2
      result[:checks] << 'Shared definition / separate instance paths'
      nested = model.entities.add_group
      child = nested.entities.add_instance(group.definition, Geom::Transformation.translation([0,2000.mm,0]))
      nested.transform!(Geom::Transformation.translation([1000.mm,0,0]))
      capture.call('nested', [nested])
      matrix = snapshots['nested'][:instances].values.first['transform']
      raise 'Nested transform mismatch' unless (matrix[3]-1).abs < 1e-8 && (matrix[7]-2).abs < 1e-8
      result[:checks] << 'Nested transforms'
      model.commit_operation
      started = false
      model.active_path = [nested, child]
      SU2MC.instance_variable_set(:@export_model, model)
      SU2MC.instance_variable_set(:@edit_inverse, model.edit_transform.inverse)
      capture.call('editing_nested', [nested])
      before = snapshots['nested'][:meshes].values.first['vertices'].flatten
      during = snapshots['editing_nested'][:meshes].values.first['vertices'].flatten
      raise 'Open edit context changes local geometry' unless before.zip(during).all? { |a,b| (a-b).abs < 1e-8 }
      before = snapshots['nested'][:instances].values.first['transform']
      during = snapshots['editing_nested'][:instances].values.first['transform']
      raise "Open edit context changes transform: #{before.inspect} -> #{during.inspect}; parent #{nested.transformation.to_a.inspect}; child #{child.transformation.to_a.inspect}; edit #{model.edit_transform.to_a.inspect}" unless before.zip(during).all? { |a,b| (a-b).abs < 1e-8 }
      model.active_path = nil
      SU2MC.instance_variable_set(:@export_model, nil)
      result[:checks] << 'Nested active edit context preserves geometry and transforms'
      File.write(File.join(OUT, 'scenes.json'), JSON.pretty_generate(snapshots))
      SU2MC.show_panel
      result[:checks] << 'Toolbar and HtmlDialog created'
      result[:ok] = true
      start_http_check(snapshots) if File.exist?(File.join(OUT, 'connection.json'))
    rescue Exception => e
      result[:ok] = false
      result[:error] = "#{e.class}: #{e.message}"
      result[:backtrace] = e.backtrace
    ensure
      model.abort_operation if started
      File.write(File.join(OUT, 'result.json'), JSON.pretty_generate(result))
    end
  end

  def self.start_http_check(snapshots)
    previous_pairing = SU2MC.instance_variable_get(:@pairing_path)
    SU2MC.instance_variable_set(:@pairing_path, File.join(OUT, 'connection.json'))
    SU2MC.instance_variable_set(:@session, 'sketchup-smoke')
    SU2MC.instance_variable_set(:@revision, 0)
    SU2MC.instance_variable_set(:@origin, [0.0, 0.0, 0.0])
    SU2MC.instance_variable_set(:@scale, 1.0)
    SU2MC.instance_variable_set(:@block, 'minecraft:white_concrete')
    SU2MC.instance_variable_set(:@mesh_hashes, {})
    SU2MC.instance_variable_set(:@instance_hashes, {})
    SU2MC.instance_variable_set(:@replace, true)
    names = %w[initial moved overlap remaining nested]
    index = 0
    sent = false
    deadline = Time.now + 45
    timer = nil
    timer = UI.start_timer(0.2, true) do
      if SU2MC.instance_variable_get(:@revision) > index
        index += 1
        sent = false
      end
      if index == names.length || Time.now > deadline
        UI.stop_timer(timer)
        File.write(File.join(OUT, 'http-result.json'), JSON.pretty_generate({ok: index == names.length,
                   revisions: index, status: SU2MC.instance_variable_get(:@status)}))
        SU2MC.instance_variable_set(:@pairing_path, previous_pairing)
        SU2MC.instance_variable_set(:@session, nil)
        SU2MC.instance_variable_set(:@pending, nil)
        SU2MC.report('开发验证已结束。请连接实际 Minecraft 世界后再同步。')
      elsif !sent
        scene = snapshots.fetch(names[index])
        SU2MC.prepare_payload(scene[:meshes], scene[:instances])
        sent = true
      end
    end
  end
end

UI.start_timer(2, false) { SU2MCSmoke.run }
