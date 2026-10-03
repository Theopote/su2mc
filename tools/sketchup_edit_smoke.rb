# frozen_string_literal: true
# Verify production auto timer, observers, and open-group edits against an isolated core.
require 'sketchup.rb'
require 'json'
require 'socket'
require 'fileutils'

module SU2MCEditSmoke
  ROOT = File.expand_path('..', __dir__)
  OUT = File.join(ROOT, '.su2mc', 'sketchup-smoke', 'edit-v051')

  def self.run
    FileUtils.mkdir_p(OUT)
    model = Sketchup.active_model
    expected = File.join(ROOT, '.su2mc', 'sketchup-smoke', 'edit-v051-model.skp')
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
    @group = group; @model = model; @stage = 0; @checks = []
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
      SU2MC.request('/v1/bind', {'session_id'=>'live-test','world_id'=>'isolated','dimension'=>'minecraft:overworld','anchor'=>[0,80,0]}) do |data|
        SU2MC.accept_status(data)
        SU2MC.instance_variable_set(:@auto, true)
        SU2MC.changed
      end
    elsif @stage == 1 && SU2MC.instance_variable_get(:@revision) >= 1
      @stage = 2
      SU2MC.request('/v1/status') do |data|
        raise 'Initial cube differs' unless data['target_blocks'] == 26
        @checks << 'Whole-model automatic initial upload: 26 blocks'
        @model.active_path = [@group]
        @model.start_operation('Live pushpull while editing', true)
        top = @model.active_entities.grep(Sketchup::Face).find { |face| face.normal.z > 0.9 }
        top.pushpull(1000.mm)
        @model.commit_operation
      end
    elsif @stage == 2 && SU2MC.instance_variable_get(:@revision) >= 2
      @stage = 3
      SU2MC.request('/v1/status') do |data|
        raise "Pushpull target differs: #{data['target_blocks']}" unless data['target_blocks'] == 34
        raise 'Group unexpectedly closed' unless @model.active_path
        @checks << 'Open group pushpull auto-updated: 34 blocks'
      end
    elsif @stage == 3
      @stage = 4
      SU2MC.request('/v1/batch?session=live-test') do |data|
        cells = data.fetch('operations').select { |op| op['op'] == 'set' }.map { |op| op['pos'] }
        raise 'Edit coordinates shifted' unless cells.map { |p| p[0] }.min == 5 && cells.map { |p| p[1] }.min == 80
        @checks << 'Nonzero group transform preserved during active editing'
        finish(true, 'Production observers and auto timer passed')
      end
    end
  rescue StandardError => error
    finish(false, error.message)
  end

  def self.finish(ok, detail)
    UI.stop_timer(@timer) if @timer
    SU2MC.instance_variable_set(:@auto, false) if defined?(SU2MC)
    SU2MC.instance_variable_set(:@connection_wanted, false) if defined?(SU2MC)
    FileUtils.mkdir_p(OUT)
    File.write(File.join(OUT, 'result.json'), JSON.pretty_generate({ok:ok, detail:detail, checks:@checks}))
    Process.kill('KILL', @launch[:pid]) if @launch
  rescue StandardError
    nil
  end
end

UI.start_timer(2, false) { SU2MCEditSmoke.run }
