# Isolated Ruby contract checks; does not load or modify SketchUp documents.
$LOADED_FEATURES << 'sketchup.rb'
module Geom; class Transformation; end; end
module Sketchup
  class ModelObserver; end
  class MaterialsObserver; end
  class LayersObserver; end
  class EntitiesObserver; end
  class Group; end
  class ComponentInstance; end
  MODEL=Struct.new(:selection,:active_path).new([Group.new],nil)
  class << self; attr_accessor :status_text; def active_model; MODEL; end; end
end
MB_YESNO=4; IDYES=6
module UI
  class << self
    attr_accessor :answer, :messages
    def messagebox(text,_flags); self.messages ||= []; messages << text; answer; end
  end
end
def file_loaded?(_file); true; end
load File.expand_path('../su-plugin/su2mc/main.rb',__dir__)
module SU2MC
  class << self
    attr_accessor :actions
    def show_panel; self.actions << :panel; end
    def sync_now; self.actions << :sync; end
    def select_roots; self.actions << :selection; end
  end
end
SU2MC.actions=[]
{auto:false, roots:[], revision:1, generation:0, scope:'model', model: Sketchup.active_model,
 core_ready:true,minecraft_online:true,session:'s',scale:1,origin:[0,0,0],minecraft_anchor:[1,80,2]}.each { |k,v| SU2MC.instance_variable_set("@#{k}",v) }
UI.answer=7
SU2MC.manual_update(:model)
raise 'Cancelled update performed an action' unless SU2MC.actions.empty?
UI.answer=IDYES
SU2MC.manual_update(:model)
raise 'Confirmed update did not open progress panel before submitting' unless SU2MC.actions==[:panel,:sync]
SU2MC.actions=[]
SU2MC.manual_update(:selection)
raise 'Selection bypassed confirmation' unless SU2MC.actions==[:panel,:selection]
UI.answer=7
SU2MC.toggle_auto
raise 'Cancelled auto enabled synchronization' if SU2MC.instance_variable_get(:@auto)
UI.answer=IDYES
SU2MC.toggle_auto
raise 'Confirmed auto did not enable' unless SU2MC.instance_variable_get(:@auto)
count=UI.messages.length
SU2MC.toggle_auto
raise 'Turning off auto asked for confirmation' unless UI.messages.length==count
status={'binding'=>{'session_id'=>'s','anchor'=>[1,80,2]},'revision'=>1,'minecraft_online'=>true,
 'scene_job'=>{'request_id'=>'j','session_id'=>'s','state'=>'complete'},'computing'=>false,
 'ready'=>true,'target_blocks'=>4,'pending'=>2,'skipped'=>1,'conflicts'=>0}
SU2MC.instance_variable_set(:@processing_job,'j'); SU2MC.instance_variable_set(:@tracking_import,true)
SU2MC.accept_status(status,quiet:true)
raise 'Build progress does not reflect acknowledgments' unless SU2MC.instance_variable_get(:@progress).values_at(:value,:total)==[2,4]
SU2MC.accept_status(status.merge('pending'=>0),quiet:true)
raise 'Completion did not reach 100 percent' unless SU2MC.instance_variable_get(:@progress).values_at(:value,:total)==[4,4]
SU2MC.set_progress('Computing')
raise 'Unknown work reported a fake percentage' unless SU2MC.instance_variable_get(:@progress)[:value].nil?
puts 'Confirmation cancel/accept, auto opt-in, and staged progress checks passed'
