# frozen_string_literal: true

# E30-D4.2 D4-T01: drive production main.rb paths under SketchUp stubs.

$LOADED_FEATURES << 'sketchup.rb'

module Geom
  class Transformation
    def initialize(*_); end
    def inverse; self; end
    def *(other); other; end
    def to_a; Array.new(16, 0.0).tap { |a| a[0] = a[5] = a[10] = a[15] = 1.0 }; end
  end
  class Point3d
    def initialize(*_); end
  end
end

module Sketchup
  class Color
    def initialize(*_); end
  end
  class ModelObserver; end
  class MaterialsObserver; end
  class LayersObserver; end
  class EntitiesObserver; end
  class AppObserver; end
  class Group; end
  class ComponentInstance; end
  class Face; end
  class Model
    attr_accessor :entities, :materials, :layers, :definitions, :selection, :active_path, :edit_transform
    def initialize
      @entities = EntitiesBag.new(self)
      @materials = ObserverHost.new
      @layers = ObserverHost.new
      @definitions = []
      @selection = []
      @active_path = nil
      @edit_transform = Geom::Transformation.new
    end
    def add_observer(_); end
    def remove_observer(_); end
  end
  class EntitiesBag
    attr_reader :parent
    def initialize(parent); @parent = parent; end
    def add_observer(_); end
    def remove_observer(_); end
    def valid?; true; end
    def grep(_); []; end
    def each; end
  end
  class ObserverHost
    def add_observer(_); end
    def remove_observer(_); end
  end
  class << self
    attr_accessor :active_model, :status_text
    def add_observer(_); end
    def read_default(*_); nil; end
    def write_default(*_); end
  end
end

module UI
  MF_CHECKED = 8
  MF_UNCHECKED = 0
  TB_NEVER_SHOWN = -1
  MB_YESNO = 4
  IDYES = 6
  class Command
    def initialize(*_); end
    def tooltip=(_); end
    def status_bar_text=(_); end
    def small_icon=(_); end
    def large_icon=(_); end
    def menu_text=(_); end
    def set_validation_proc; end
  end
  class Toolbar
    def initialize(*_); end
    def add_item(_); end
    def get_last_state; 0; end
    def show; end
    def restore; end
  end
  class HtmlDialog
    STYLE_DIALOG = 0
    def initialize(**_); end
    def set_file(_); end
    def add_action_callback(*_); end
    def show; end
    def visible?; false; end
    def bring_to_front; end
    def execute_script(_); end
  end
  class << self
    attr_accessor :messages, :answer
    def menu(_); MenuBag.new; end
    def start_timer(*_); 1; end
    def stop_timer(_); end
    def messagebox(text, _flags = 0); self.messages ||= []; messages << text; answer || IDYES; end
    def refresh_toolbars; end
    def openpanel(*_); nil; end
  end
  class MenuBag
    def add_submenu(_); self; end
    def add_item(_); end
  end
end

MB_YESNO = UI::MB_YESNO
IDYES = UI::IDYES
MF_CHECKED = UI::MF_CHECKED
MF_UNCHECKED = UI::MF_UNCHECKED
TB_NEVER_SHOWN = UI::TB_NEVER_SHOWN

def file_loaded?(_); true; end
def file_loaded(_); end

load File.expand_path('../su-plugin/su2mc/main.rb', __dir__)

def check(value, detail)
  raise detail unless value
end

model_a = Sketchup::Model.new
model_b = Sketchup::Model.new
Sketchup.active_model = model_a

SU2MC.instance_variable_set(:@auto_wanted, false)
SU2MC.instance_variable_set(:@auto, false)
SU2MC.instance_variable_set(:@auto_pause_reasons, Set.new)
SU2MC.instance_variable_set(:@document_paused, false)
SU2MC.instance_variable_set(:@sync_abort, false)
SU2MC.instance_variable_set(:@paused_auto_for_document, false)
SU2MC.instance_variable_set(:@storage_fault, false)
SU2MC.instance_variable_set(:@connection_wanted, true)
SU2MC.instance_variable_set(:@dirty, false)
SU2MC.instance_variable_set(:@pending, nil)
SU2MC.instance_variable_set(:@pending_document_token, nil)
SU2MC.instance_variable_set(:@model, nil)
SU2MC.instance_variable_set(:@document_token, nil)
SU2MC.instance_variable_set(:@observer, SU2MC::Changes.new)
SU2MC.instance_variable_set(:@material_observer, SU2MC::MaterialChanges.new)
SU2MC.instance_variable_set(:@layer_observer, SU2MC::LayerChanges.new)
SU2MC.instance_variable_set(:@geometry_observer, SU2MC::GeometryChanges.new)
SU2MC.instance_variable_set(:@watched_entities, [])
SU2MC.instance_variable_set(:@observer_attach, { model: false, materials: false, layers: false, entities: false })
SU2MC.instance_variable_set(:@mesh_cache, {})
SU2MC.instance_variable_set(:@mesh_cache_epoch, 0)
SU2MC.instance_variable_set(:@generation, 1)
SU2MC.instance_variable_set(:@sync_job, nil)
SU2MC.instance_variable_set(:@status, '')
SU2MC.instance_variable_set(:@busy, false)
SU2MC.instance_variable_set(:@exporting, false)
SU2MC.instance_variable_set(:@starting, false)
SU2MC.instance_variable_set(:@processing_job, nil)
SU2MC.instance_variable_set(:@upload_id, nil)
SU2MC.instance_variable_set(:@session, 'sess-test')
SU2MC.instance_variable_set(:@dialog, nil)
SU2MC.instance_variable_set(:@auto_command, nil)

# --- Auto OFF → A→B→A stays OFF ---
SU2MC.bind_model(model_a)
token_a = SU2MC.instance_variable_get(:@document_token)
check(!SU2MC.instance_variable_get(:@auto_wanted), 'start auto_wanted false')
Sketchup.active_model = model_b
SU2MC.leave_bound_document!(model_b)
check(!SU2MC.instance_variable_get(:@auto_wanted), 'leave keeps auto_wanted false')
check(!SU2MC.instance_variable_get(:@auto), 'leave effective false')
Sketchup.active_model = model_a
SU2MC.resume_bound_document_if_active!
check(!SU2MC.instance_variable_get(:@auto_wanted), 'return keeps auto_wanted false')
check(!SU2MC.instance_variable_get(:@auto), 'A→B→A OFF must not enable auto')

# --- Auto ON → A→B→A restores ---
SU2MC.instance_variable_set(:@auto_wanted, true)
SU2MC.recompute_auto_effective!
check(SU2MC.instance_variable_get(:@auto), 'auto ON effective')
SU2MC.instance_variable_set(:@dirty, true)
Sketchup.active_model = model_b
SU2MC.leave_bound_document!(model_b)
check(SU2MC.instance_variable_get(:@auto_wanted), 'leave keeps wanted ON')
check(SU2MC.instance_variable_get(:@dirty), 'leave preserves dirty')
check(SU2MC.instance_variable_get(:@document_paused), 'leave sets document_paused')
check(!SU2MC.instance_variable_get(:@auto), 'leave clears effective')
Sketchup.active_model = model_a
SU2MC.resume_bound_document_if_active!
check(SU2MC.instance_variable_get(:@auto_wanted), 'return keeps wanted')
check(SU2MC.instance_variable_get(:@auto), 'return restores effective')
check(!SU2MC.instance_variable_get(:@document_paused), 'return clears document_paused')

# --- Mid-upload leave / resume ---
payload = { 'session_id' => 'sess-test', 'request_id' => 'req-1', 'document_token' => token_a }
SU2MC.instance_variable_set(:@pending, [payload, {}, {}, {}])
SU2MC.instance_variable_set(:@pending_document_token, token_a)
SU2MC.instance_variable_set(:@upload_id, 'req-1')
Sketchup.active_model = model_b
SU2MC.leave_bound_document!(model_b)
check(SU2MC.instance_variable_get(:@pending), 'upload pending kept')
check(SU2MC.instance_variable_get(:@document_paused), 'document_paused after leave')
check(!SU2MC.instance_variable_get(:@sync_abort), 'leave must not set user_cancel sync_abort')
Sketchup.active_model = model_a
SU2MC.resume_bound_document_if_active!
check(!SU2MC.instance_variable_get(:@document_paused), 'resume clears document_paused')
allowed = SU2MC::DocumentLifecycle.upload_continuation_allowed?(
  token_a, token_a, token_a,
  user_cancel: !!SU2MC.instance_variable_get(:@sync_abort),
  document_pause: !!SU2MC.instance_variable_get(:@document_paused),
  storage_fault: false
)
check(allowed, 'after resume upload continuation allowed')

# --- Observer fail-closed ---
SU2MC.instance_variable_set(:@dirty, false)
SU2MC.geometry_changed(nil)
check(!SU2MC.instance_variable_get(:@dirty), 'unknown entities must not dirty')

# --- SyncJob document binding ---
job = SU2MC.begin_sync_job(:manual_full)
check(job[:document_token] == token_a, 'manual job stamps document_token')
check(SU2MC::SyncJob.prepare_clear_revoked?(job, document_token: token_a, current_job_id: job[:job_id]),
      'matching clear_revoked ok')
check(!SU2MC::SyncJob.prepare_clear_revoked?(job, document_token: token_a + 1, current_job_id: job[:job_id]),
      'cross-doc clear_revoked denied')

# --- Storage fault does not clear auto_wanted ---
SU2MC.instance_variable_set(:@auto_wanted, true)
SU2MC.enter_storage_fault!(message: 'fault', keep_pending: true)
check(SU2MC.instance_variable_get(:@auto_wanted), 'fault keeps auto_wanted')
check(!SU2MC.instance_variable_get(:@auto), 'fault clears effective')

puts 'ruby_document_recovery_harness: ok'
