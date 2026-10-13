# frozen_string_literal: true
# Native HTTP + real EntitiesBuilder in a disposable unsaved SketchUp model.
require 'sketchup.rb'
require 'json'
require 'socket'
require 'fileutils'
module SU2MCReverseSmoke
  ROOT = File.expand_path('..', __dir__)
  OUT = File.join(ROOT, '.su2mc', 'sketchup-smoke', 'reverse-v060')
  def self.run
    @model = Sketchup.active_model
    raise 'Disposable model required' unless File.expand_path(@model.path) == File.join(ROOT,'.su2mc','sketchup-smoke','reverse-v060-model.skp')
    load File.join(ROOT,'su-plugin','su2mc','main.rb')
    @model.entities.clear!
    socket=TCPServer.new('127.0.0.1',0); port=socket.addr[1]; socket.close
    @launch=SU2MC::Service.launch(port,directory: OUT)
    SU2MC.instance_variable_set(:@pairing_path,File.join(OUT,'connection.json'))
    SU2MC.instance_variable_set(:@scale,2.0)
    @stage=0; @checks=[]; @deadline=Time.now+90
    @timer=UI.start_timer(0.25,true) { step }
  rescue StandardError => e
    finish(false,e.message)
  end
  def self.step
    raise "Timeout stage #{@stage}: #{SU2MC.instance_variable_get(:@status)}" if Time.now>@deadline
    return if SU2MC.instance_variable_get(:@busy)
    if @stage==0
      return unless File.file?(File.join(OUT,'connection.json'))
      @stage=1
      SU2MC.request('/v1/bind',{'world_id'=>'isolated-reverse','session_id'=>'reverse-test','dimension'=>'minecraft:overworld','anchor'=>[100,80,-200],'owned'=>[]}) do |data|
        SU2MC.accept_status(data,quiet:true)
        fixture=JSON.parse(File.read(File.join(OUT,'input.json')))
        SU2MC.request('/v1/reverse',fixture) do |reply|
          raise 'Merge count' unless reply['stats']['merged_faces']==12
          @checks << 'authenticated upload and greedy merge 101 blocks to 12 faces'
          SU2MC.instance_variable_set(:@connection_wanted,true)
          SU2MC.instance_variable_set(:@next_health,Time.at(0))
          @stage=2
        end
      end
    elsif @stage==2
      group=@model.entities.grep(Sketchup::Group).find { |g| g.get_attribute('SU2MC','reverse_job')=='reverse-smoke-v060' }
      return unless group && SU2MC.instance_variable_get(:@status).include?('Minecraft 导入完成')
      raise 'Face count' unless group.entities.grep(Sketchup::Face).length==12
      raise 'Scale / axis / origin' unless (group.bounds.min.x.to_m+1).abs<0.00001 && (group.bounds.min.y.to_m+5).abs<0.00001 && (group.bounds.max.z.to_m-5).abs<0.00001
      raise 'Material count' unless group.entities.grep(Sketchup::Face).map { |f| f.material.name }.uniq.length==2
      @checks << 'production idle receiver imports colored group at inverse axes and 2 blocks/m'
      @checks << 'reference coordinate stored without adding absolute world offset'
      SU2MC.request('/v1/reverse?session=reverse-test') do |reply|
        raise 'Not acknowledged' unless reply['job_id'].nil?
        # Resend receipt locally: deduplication must keep the same group.
        before=@model.entities.grep(Sketchup::Group).length
        result=SU2MC.import_reverse_mesh(@model,{'job_id'=>'reverse-smoke-v060'})
        raise 'Duplicate import' unless result==group && @model.entities.grep(Sketchup::Group).length==before
        @checks << 'receipt clears queue and duplicate receipt does not add group'
        meshes={}; instances={}
        SU2MC.instance_variable_set(:@slice_deadline, SU2MC.monotonic+60)
        SU2MC.instance_variable_set(:@used_cache_keys, {})
        SU2MC.instance_variable_set(:@export_hashes, {})
        SU2MC.collect(group,SU2MC::IDENTITY,[],meshes,instances)
        raise 'Visible import missing from full collection' if meshes.empty? || instances.empty?
        @checks << 'visible imported group included in full forward collection'
        @model.undo
        raise 'Undo failed' if group.valid?
        @checks << 'entire import undone in one operation'
        finish(true,'native HTTP + SketchUp reverse import passed')
      end
      @stage=3
    end
  rescue StandardError => e
    finish(false,e.message)
  end
  def self.finish(ok,detail)
    UI.stop_timer(@timer) if @timer
    SU2MC.instance_variable_set(:@auto,false) if defined?(SU2MC)
    SU2MC.instance_variable_set(:@connection_wanted,false) if defined?(SU2MC)
    FileUtils.mkdir_p(OUT)
    File.write(File.join(OUT,'result.json'),JSON.pretty_generate({ok:ok,detail:detail,checks:@checks}))
    Process.kill('KILL',@launch[:pid]) if @launch
  end
end
UI.start_timer(2,false) { SU2MCReverseSmoke.run }
