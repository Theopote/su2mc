# frozen_string_literal: true
# Verify production auto timer, observers, and open-group edits against an isolated core.
require 'sketchup.rb'
require 'json'
require 'socket'
require 'fileutils'

module SU2MCColorSmoke
  ROOT = File.expand_path('..', __dir__)
  OUT = File.join(ROOT, '.su2mc', 'sketchup-smoke', 'color')

  def self.run
    FileUtils.mkdir_p(OUT)
    model = Sketchup.active_model
    expected = File.join(ROOT, '.su2mc', 'sketchup-smoke', 'color-model.skp')
    raise 'Disposable model required' unless File.expand_path(model.path) == expected || File.expand_path(model.path) == File.join(ROOT, '.su2mc', 'sketchup-smoke', 'color-faces-model.skp')
    load File.join(ROOT, 'su-plugin', 'su2mc', 'main.rb')
    # Only disposable geometry in this model is modified; no save is performed.
    model.active_path = nil
    model.start_operation('Prepare isolated live test', true)
    model.entities.clear!
    group = model.entities.add_group
    face = group.entities.add_face([0,0,0], [3000.mm,0,0], [3000.mm,3000.mm,0], [0,3000.mm,0])
    face.reverse! if face.normal.z < 0
    face.pushpull(3000.mm)
    group.transform!(Geom::Transformation.translation([5000.mm,0,0]))
    model.commit_operation
    socket = TCPServer.new('127.0.0.1', 0); port = socket.addr[1]; socket.close
    @launch = SU2MC::Service.launch(port, directory: OUT)
    SU2MC.instance_variable_set(:@pairing_path, File.join(OUT, 'connection.json'))
    SU2MC.bind_model(model)
    SU2MC.instance_variable_set(:@scope, 'model')
    SU2MC.instance_variable_set(:@roots, [])
    SU2MC.instance_variable_set(:@scale, 1.0)
    @material = model.materials.add('SU2MC color smoke')
    @material.color = Sketchup::Color.new(142,33,33)
    group.material = @material
    SU2MC.instance_variable_set(:@mode, 'color')
    SU2MC.instance_variable_set(:@palette, 'concrete')
    @checks = []
    SU2MC.instance_variable_set(:@export_model, model)
    SU2MC.instance_variable_set(:@edit_inverse, Geom::Transformation.new)
    painted = group.entities.grep(Sketchup::Face).min_by(&:persistent_id)
    front = model.materials.add('front'); front.color = Sketchup::Color.new(10,20,30)
    back = model.materials.add('back'); back.color = Sketchup::Color.new(40,50,60)
    painted.material = front; painted.back_material = back
    capture = proc do
      SU2MC.instance_variable_set(:@face_count, 0)
      fiber = Fiber.new do
        meshes = {}; instances = {}
        SU2MC.collect(group, SU2MC::IDENTITY, [], meshes, instances)
        [meshes, instances]
      end
      result = fiber.resume
      result = fiber.resume while fiber.alive?
      result
    end
    meshes, instances = capture.call
    raise 'Front RGB extraction failed' unless meshes.values.first['colors'].first == [10,20,30]
    raise 'Inherited RGB extraction failed' unless instances.values.first['color'] == [142,33,33]
    painted.material = nil
    meshes, = capture.call
    raise 'Back RGB fallback failed' unless meshes.values.first['colors'].first == [40,50,60]
    painted.back_material = nil
    @checks << 'Real Face front/back RGB and instance inheritance extraction passed'
    @group = group; @model = model; @stage = 0
    @deadline = Time.now + 45
    @timer = UI.start_timer(0.25, true) { step }
  rescue StandardError => error
    finish(false, error.message)
  end

  def self.step
    return finish(false, "Stage #{@stage} timeout: #{SU2MC.instance_variable_get(:@status)}") if Time.now > @deadline
    return if SU2MC.instance_variable_get(:@busy) || SU2MC.instance_variable_get(:@exporting)
    if @stage == 0
      return unless File.file?(File.join(OUT, 'connection.json'))
      @stage = 1
      SU2MC.request('/v1/bind', {'session_id'=>'color-test','world_id'=>'isolated','dimension'=>'minecraft:overworld','anchor'=>[0,80,0]}) do |data|
        SU2MC.accept_status(data)
        SU2MC.instance_variable_set(:@auto, true)
        SU2MC.changed
      end
    elsif @stage == 1 && SU2MC.instance_variable_get(:@revision) >= 1
      @stage = 2
      SU2MC.request('/v1/batch?session=color-test') do |data|
        ops = data.fetch('operations')
        raise 'Inherited red material differs' unless ops.length == 26 && ops.all? { |op| op['block'] == 'minecraft:red_concrete' }
        @recomputed = data['metrics'] && data['metrics']['recomputed_instances']
        SU2MC.request('/v1/ack', {'session_id'=>'color-test','batch_id'=>data['batch_id'],'results'=>['ok']*ops.length}) do |status|
          @recomputed = status['metrics']['recomputed_instances']
          @checks << 'Inherited group color: 26 red concrete blocks'
          @material.color = Sketchup::Color.new(44,46,143)
        end
      end
    elsif @stage == 2 && SU2MC.instance_variable_get(:@revision) >= 2
      @stage = 3
      SU2MC.request('/v1/status') do |data|
        raise 'Material edit recomputed geometry' unless data['metrics']['recomputed_instances'] == @recomputed
        @checks << 'MaterialsObserver automatically detected RGB edit; geometry reused'
      end
    elsif @stage == 3
      @stage = 4
      SU2MC.request('/v1/batch?session=color-test') do |data|
        ops = data.fetch('operations')
        raise 'Blue recolor differs' unless ops.length == 26 && ops.all? { |op| op['block'] == 'minecraft:blue_concrete' }
        @checks << 'Color-only revision: 26 blue set operations, no release'
        finish(true, 'Real SketchUp materials and production automatic sync passed')
      end

    end
  rescue StandardError => error
    finish(false, error.message)
  end

  def self.finish(ok, detail)
    UI.stop_timer(@timer) if @timer
    SU2MC.instance_variable_set(:@auto, false) if defined?(SU2MC)
    FileUtils.mkdir_p(OUT)
    File.write(File.join(OUT, 'result.json'), JSON.pretty_generate({ok:ok, detail:detail, checks:@checks}))
    Process.kill('KILL', @launch[:pid]) if @launch
  rescue StandardError
    nil
  end
end

UI.start_timer(2, false) { SU2MCColorSmoke.run }
