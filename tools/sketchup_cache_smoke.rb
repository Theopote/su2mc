# frozen_string_literal: true
# Real API regression: localized geometry export, material-only cache, idle reconnect.
require 'sketchup.rb'
require 'json'
require 'fileutils'
require 'socket'
module SU2MCCacheSmoke
  ROOT = File.expand_path('..', __dir__)
  OUT = File.join(ROOT, '.su2mc', 'sketchup-smoke', 'cache-v2')
  def self.run
    FileUtils.mkdir_p(OUT)
    @model = Sketchup.active_model
    raise 'Disposable model required' unless File.expand_path(@model.path) == File.join(ROOT, '.su2mc', 'sketchup-smoke', 'cache-model-v2.skp')
    load File.join(ROOT, 'su-plugin', 'su2mc', 'main.rb')
    @model.active_path = nil
    @model.start_operation('Prepare isolated cache test', true)
    @model.entities.clear!
    @material = @model.materials.add('cache smoke red')
    @material.color = Sketchup::Color.new(142,33,33)
    groups = [5,20].map do |x|
      group=@model.entities.add_group
      face=group.entities.add_face([0,0,0],[3000.mm,0,0],[3000.mm,3000.mm,0],[0,3000.mm,0])
      face.reverse! if face.normal.z < 0
      face.pushpull(3000.mm)
      group.transform!(Geom::Transformation.translation([x*1000.mm,0,0]))
      group
    end
    @group,@other=groups
    @group.entities.grep(Sketchup::Face).each { |face| face.material=@material }
    @folder=@model.layers.add_folder('cache smoke folder')
    @tag=@model.layers.add('cache smoke tag'); @folder.add_layer(@tag); @other.layer=@tag
    @model.commit_operation
    reserve=TCPServer.new('127.0.0.1',0); @port=reserve.addr[1]; reserve.close
    @launch=SU2MC::Service.launch(@port,directory:OUT)
    SU2MC.instance_variable_set(:@pairing_path,File.join(OUT,'connection.json'))
    SU2MC.bind_model(@model)
    SU2MC.instance_variable_set(:@scope,'model')
    SU2MC.instance_variable_set(:@scale,1.0)
    SU2MC.instance_variable_set(:@mode,'color')
    SU2MC.instance_variable_set(:@palette,'concrete')
    @checks=[]; @stage=0; @deadline=Time.now+90
    @timer=UI.start_timer(0.25,true) { step }
  rescue StandardError=>e
    finish(false,e.message)
  end
  def self.call(path,payload=nil,&callback)
    SU2MC.request(path,payload,failure:proc { |error| finish(false,error) }) do |data|
      begin
        callback.call(data)
      rescue StandardError=>e
        finish(false,e.message)
      end
    end
  end
  def self.metrics
    SU2MC.instance_variable_get(:@export_metrics)
  end
  def self.bind(session)
    call('/v1/bind',{'session_id'=>session,'world_id'=>'isolated','dimension'=>'minecraft:overworld','anchor'=>[0,80,0]}) do |data|
      SU2MC.accept_status(data)
      SU2MC.instance_variable_set(:@auto,true)
      SU2MC.changed
    end
  end
  def self.step
    return finish(false,"Stage #{@stage} timeout: #{SU2MC.instance_variable_get(:@status)}") if Time.now>@deadline
    return if SU2MC.instance_variable_get(:@busy)||SU2MC.instance_variable_get(:@exporting)
    revision=SU2MC.instance_variable_get(:@revision)
    if @stage==0
      return unless File.file?(File.join(OUT,'connection.json'))
      @stage=1; bind('cache-test')
    elsif @stage==1 && revision>=1
      @stage=2
      call('/v1/status') do |data|
        raise 'Initial geometry differs' unless data['target_blocks']==52 && metrics[:built]==3
        @checks << 'Initial two cubes: 52 blocks, three definition meshes built'
        @model.start_operation('Move one instance',true)
        @group.transform!(Geom::Transformation.translation([1000.mm,0,0]))
        @model.commit_operation
      end
    elsif @stage==2 && revision>=2
      @stage=3
      raise "Move rebuilt meshes: #{metrics}" unless metrics[:built]==0 && metrics[:reused]==3
      @checks << 'Move-only export reused all meshes and geometry/color hashes'
      @other_mesh=SU2MC.instance_variable_get(:@mesh_cache)[SU2MC.mesh_cache_key(@other.entities)][:mesh]
      @model.start_operation('Edit one definition',true)
      @group.entities.grep(Sketchup::Face).find { |face|face.normal.z>0.9 }.pushpull(1000.mm)
      @model.commit_operation
    elsif @stage==3 && revision>=3
      @stage=4
      raise "Localized edit cache differs: #{metrics}" unless metrics[:built]==1 && metrics[:reused]==2
      raise 'Untouched mesh object changed' unless SU2MC.instance_variable_get(:@mesh_cache)[SU2MC.mesh_cache_key(@other.entities)][:mesh].equal?(@other_mesh)
      call('/v1/status') do |data|
        raise 'Pushpull geometry differs' unless data['target_blocks']==60
        @geometry_count=data['metrics']['recomputed_instances']; @uploads=data['metrics']['mesh_uploads']
        @checks << 'One-definition pushpull rebuilt one mesh and reused the untouched definition'
        @material.color=Sketchup::Color.new(44,46,143)
      end
    elsif @stage==4 && revision>=4
      @stage=5
      raise 'Material edit rebuilt mesh geometry' unless metrics[:built]==0
      call('/v1/status') do |data|
        raise 'Material edit recomputed core geometry' unless data['metrics']['recomputed_instances']==@geometry_count
        raise 'Material edit uploaded full meshes' unless data['metrics']['mesh_uploads']==@uploads
        raise 'Material color differs' unless data['color_matches'].any? { |m|m['block']=='minecraft:blue_concrete' }
        @checks << 'Face material RGB edit reused SU geometry and core voxels; colors-only patch'
        @folder.visible=false
      end
    elsif @stage==5 && revision>=5
      @stage=6
      call('/v1/status') do |data|
        raise 'Hidden tag folder still exported' unless data['target_blocks']==34
        @checks << 'Folder visibility invalidated cache and removed its instances'
        @folder.visible=true
      end
    elsif @stage==6 && revision>=6
      @stage=7
      call('/v1/status') do |data|
        raise 'Folder restore differs' unless data['target_blocks']==60
        SU2MC.instance_variable_set(:@auto,false)
        Process.kill('KILL',@launch[:pid]); @launch=nil
        @checks << 'Tag folder restore: 60 blocks'
      end
    elsif @stage==7 && !SU2MC.instance_variable_get(:@core_ready)
      @stage=8
      @checks << 'Idle HTTP health polling detected isolated core shutdown'
      @launch=SU2MC::Service.launch(@port,directory:OUT)
    elsif @stage==8 && SU2MC.instance_variable_get(:@core_ready)
      @stage=9
      @checks << 'Idle polling recovered after isolated core restart'
      bind('cache-restarted')
    elsif @stage==9 && revision>=1 && SU2MC.instance_variable_get(:@session)=='cache-restarted'
      @stage=10
      call('/v1/status') do |data|
        raise 'Restart did not refill scene' unless data['target_blocks']==60
        @checks << 'New binding triggered automatic full resend without further model edits'
        finish(true,'Cache, material, tag visibility, and idle reconnect passed')
      end
    end
  rescue StandardError=>e
    finish(false,e.message)
  end
  def self.finish(ok,detail)
    UI.stop_timer(@timer) if @timer
    if defined?(SU2MC)
      SU2MC.instance_variable_set(:@auto,false)
      SU2MC.instance_variable_set(:@connection_wanted,false)
    end
    FileUtils.mkdir_p(OUT)
    File.write(File.join(OUT,'result.json'),JSON.pretty_generate({ok:ok,detail:detail,checks:@checks}))
    Process.kill('KILL',@launch[:pid]) if @launch
  rescue StandardError
    nil
  end
end
UI.start_timer(2,false) { SU2MCCacheSmoke.run }
