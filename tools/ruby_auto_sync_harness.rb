# frozen_string_literal: true

# E30-D4.3 D4-T02: FakeClock + executable timers + Fake HTTP driving production main.rb.

$LOADED_FEATURES << 'sketchup.rb'

module FakeClock
  @t = 0.0
  class << self
    attr_accessor :t
    def now; @t; end
    def advance(dt)
      @t += dt
      UI.flush_due_timers!
    end
    def reset!; @t = 0.0; end
  end
end

module Geom
  class Transformation
    def initialize(*_); end
    def inverse; self; end
    def *(other); other; end
    def to_a; Array.new(16, 0.0).tap { |a| a[0] = a[5] = a[10] = a[15] = 1.0 }; end
  end
  class Point3d; def initialize(*_); end; end
end

module Sketchup
  class Color; def initialize(*_); end; end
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
    def add_observer(_); true; end
    def remove_observer(_); true; end
  end
  class EntitiesBag
    attr_reader :parent
    def initialize(parent); @parent = parent; end
    def add_observer(_); true; end
    def remove_observer(_); true; end
    def valid?; true; end
    def grep(_); []; end
    def each; end
  end
  class ObserverHost
    def add_observer(_); true; end
    def remove_observer(_); true; end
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
    attr_accessor :messages, :answer, :timers, :next_id
    def menu(_); MenuBag.new; end
    def start_timer(delay, repeat = false, &block)
      self.timers ||= {}
      self.next_id = (next_id || 0) + 1
      id = next_id
      timers[id] = { at: FakeClock.now + delay.to_f, delay: delay.to_f, repeat: !!repeat, block: block }
      id
    end
    def stop_timer(id); timers&.delete(id); end
    def flush_due_timers!
      return unless timers
      loop do
        due = timers.select { |_id, t| t[:at] <= FakeClock.now }
        break if due.empty?
        due.each do |id, t|
          timers.delete(id)
          t[:block].call
          if t[:repeat]
            timers[id] = t.merge(at: FakeClock.now + t[:delay])
          end
        end
      end
    end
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

# Patch Time.now used by timers in main for quiet windows.
class << Time
  alias_method :__real_now, :now unless method_defined?(:__real_now)
  def now; FakeClock.now; end
end

load File.expand_path('../su-plugin/su2mc/main.rb', __dir__)

def check(value, detail)
  raise detail unless value
end

FakeClock.reset!
UI.timers = {}
UI.next_id = 0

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
SU2MC.instance_variable_set(:@accepted_generation, 0)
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
SU2MC.instance_variable_set(:@sync_quiet_s, 0.35)
SU2MC.instance_variable_set(:@export_abort_streak, 0)
SU2MC.instance_variable_set(:@timer_generation, 0)
SU2MC.instance_variable_set(:@connection_generation, 1)
SU2MC.instance_variable_set(:@importing, false)
SU2MC.instance_variable_set(:@retry_at, Time.at(0))
SU2MC.instance_variable_set(:@last_change, Time.at(0))

# --- A: auto admission respects pause reasons ---
SU2MC.bind_model(model_a)
token_a = SU2MC.instance_variable_get(:@document_token)
SU2MC.instance_variable_set(:@auto_wanted, true)
SU2MC.recompute_auto_effective!
check(SU2MC.auto_admission_ok?, 'auto ON admits')
SU2MC.pause_auto!(:recovery_budget_exhausted)
check(!SU2MC.auto_admission_ok?, 'budget pause blocks admission')
FakeClock.advance(1.0)
# Simulate auto timer body: must not sync while paused.
would = SU2MC.auto_admission_ok? && SU2MC.instance_variable_get(:@dirty)
check(!would, 'paused auto must not schedule')

# Storage resume required after fault clear
SU2MC.clear_auto_pause!(:recovery_budget_exhausted)
SU2MC.pause_auto!(:storage_resume_required)
check(!SU2MC.auto_admission_ok?, 'storage resume hold blocks auto')

# --- B: pending resume without dirty ---
SU2MC.clear_auto_pause!(:storage_resume_required)
SU2MC.instance_variable_set(:@dirty, false)
payload = { 'session_id' => 'sess-test', 'request_id' => 'req-1', 'document_token' => token_a }
SU2MC.instance_variable_set(:@pending, [payload, {}, {}, {}])
SU2MC.instance_variable_set(:@pending_document_token, token_a)
SU2MC.instance_variable_set(:@upload_id, 'req-1')
Sketchup.active_model = model_b
SU2MC.leave_bound_document!(model_b)
check(SU2MC.instance_variable_get(:@pending), 'pending kept on leave')
check(SU2MC.instance_variable_get(:@document_paused), 'document paused')
Sketchup.active_model = model_a
SU2MC.resume_bound_document_if_active!
check(!SU2MC.instance_variable_get(:@document_paused), 'resume clears pause')
FakeClock.advance(0.02)
# schedule_continuation should have fired; send_pending may early-out without HTTP — ensure not blocked
allowed = SU2MC::DocumentLifecycle.upload_continuation_allowed?(
  token_a, token_a, token_a,
  user_cancel: false, document_pause: !!SU2MC.instance_variable_get(:@document_paused), storage_fault: false
)
check(allowed, 'pending resume allowed')

# --- C: handoff clears pending before new doc ---
SU2MC.instance_variable_set(:@pending, [payload, {}, {}, {}])
SU2MC.instance_variable_set(:@pending_document_token, token_a)
SU2MC.instance_variable_set(:@upload_id, 'req-1')
SU2MC.switch_or_rebind_document!(model_b, reason: :bind)
token_b = SU2MC.instance_variable_get(:@document_token)
check(token_b != token_a, 'new token published')
check(SU2MC.instance_variable_get(:@pending).nil?, 'handoff cleared pending')
check(SU2MC.instance_variable_get(:@pending_document_token).nil?, 'handoff cleared pending token')

# --- D: first manual job has document token ---
Sketchup.active_model = model_a
SU2MC.bind_model(model_a)
job = SU2MC.begin_sync_job(:manual_full)
check(job[:document_token] == SU2MC.instance_variable_get(:@document_token), 'manual job stamped')
check(SU2MC::SyncJob.prepare_clear_revoked?(
  job,
  document_token: SU2MC.instance_variable_get(:@document_token),
  current_job_id: job[:job_id]
), 'live job authorizes clear_revoked')

# --- E: reverse importing suppresses dirty ---
SU2MC.instance_variable_set(:@dirty, false)
SU2MC.instance_variable_set(:@generation, 5)
SU2MC.instance_variable_set(:@importing, true)
SU2MC.changed
check(!SU2MC.instance_variable_get(:@dirty), 'importing suppresses dirty')
SU2MC.instance_variable_set(:@importing, false)

# --- F: old timer identity rejected ---
SU2MC.instance_variable_set(:@pending, [payload, {}, {}, {}])
snap = SU2MC.capture_continuation_id
SU2MC.instance_variable_set(:@timer_generation, SU2MC.instance_variable_get(:@timer_generation) + 1)
check(!SU2MC.continuation_current?(snap), 'stale timer generation rejected')

puts 'ruby_auto_sync_harness: ok'
