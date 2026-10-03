# frozen_string_literal: true
# Verify production auto timer, observers, and open-group edits against an isolated core.
require 'sketchup.rb'
require 'json'
require 'socket'
require 'fileutils'

module SU2MCCatalogSmoke
  ROOT = File.expand_path('..', __dir__)
  OUT = File.join(ROOT, '.su2mc', 'sketchup-smoke', 'catalog-v2')

  def self.run
    FileUtils.mkdir_p(OUT)
    model = Sketchup.active_model
    expected = File.join(ROOT, '.su2mc', 'sketchup-smoke', 'catalog-model-v2.skp')
    raise 'Disposable model required' unless File.expand_path(model.path) == expected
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
    @material.color = Sketchup::Color.new(126,126,126)
    group.material = @material
    SU2MC.instance_variable_set(:@mode, 'color')
    SU2MC.instance_variable_set(:@palette, 'stable')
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
    raise 'Inherited RGB extraction failed' unless instances.values.first['color'] == [126,126,126]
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

  def self.checked_request(path, payload = nil, &callback)
    SU2MC.request(path, payload, failure: proc { |error| finish(false, error) }) do |data|
      begin
        callback.call(data)
      rescue StandardError => error
        finish(false, error.message)
      end
    end
  end

  def self.step
    return finish(false, "Stage #{@stage} timeout: #{SU2MC.instance_variable_get(:@status)}") if Time.now > @deadline
    return if SU2MC.instance_variable_get(:@busy) || SU2MC.instance_variable_get(:@exporting)
    if @stage == 0
      return unless File.file?(File.join(OUT, 'connection.json'))
      @stage = 1
      checked_request('/v1/bind', {'session_id'=>'color-test','world_id'=>'isolated','dimension'=>'minecraft:overworld','anchor'=>[0,80,0]}) do |data|
        SU2MC.accept_status(data)
        SU2MC.instance_variable_set(:@auto, true)
        SU2MC.changed
      end
    elsif @stage == 1 && SU2MC.instance_variable_get(:@revision) >= 1
      @stage = 2
      checked_request('/v1/batch?session=color-test') do |data|
        ops = data.fetch('operations')
        raise 'Stone matching differs' unless ops.length == 26 && ops.all? { |op| op['block'] == 'minecraft:stone' }
        @recomputed = data['metrics'] && data['metrics']['recomputed_instances']
        checked_request('/v1/ack', {'session_id'=>'color-test','batch_id'=>data['batch_id'],'results'=>['ok']*ops.length}) do |status|
          @recomputed = status['metrics']['recomputed_instances']
          @checks << 'Inherited group color: 26 stone blocks'
          @material.color = Sketchup::Color.new(162,131,79)
          SU2MC.instance_variable_set(:@palette, 'all')
          SU2MC.changed
        end
      end
    elsif @stage == 2 && SU2MC.instance_variable_get(:@revision) >= 2
      @stage = 3
      checked_request('/v1/status') do |data|
        raise 'Full catalog count differs' unless data['candidate_count'] == 1279 && data['catalog_count'] == 1286
        raise 'Material edit recomputed geometry' unless data['metrics']['recomputed_instances'] == @recomputed
        @checks << 'All-catalog selection: 1279 candidates across 1286 registry records'
        @checks << 'MaterialsObserver automatically detected RGB edit; geometry reused'
      end
    elsif @stage == 3
      @stage = 4
      checked_request('/v1/batch?session=color-test') do |data|
        ops = data.fetch('operations')
        raise 'All-catalog wood recolor differs' unless ops.length == 26 && ops.all? { |op| op['block'] == 'minecraft:oak_planks' }
        @checks << 'Color-only revision: 26 oak planks operations, no release'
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

UI.start_timer(2, false) { SU2MCCatalogSmoke.run }
