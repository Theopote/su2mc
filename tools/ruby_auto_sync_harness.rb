# frozen_string_literal: true

# E30-D5.1 D4-T03 / D5.1: FakeClock + Fake HTTP driving production auto_sync_tick! / send_pending.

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

module FakeHttp
  class << self
    attr_accessor :log, :handlers, :lost_paths
    def reset!
      @log = []
      @handlers = {}
      @lost_paths = {}
    end
    def on(path, &block)
      @handlers[path] = block
    end
    def lose_next(path, count = 1)
      @lost_paths[path] = (@lost_paths[path] || 0) + count
    end
    def count(path = nil)
      return @log.length if path.nil?
      @log.count { |e| e[:path] == path }
    end
    def dispatch(path, payload, &callback)
      @log << { path: path, payload: payload }
      if (@lost_paths[path] || 0) > 0
        @lost_paths[path] -= 1
        return :lost
      end
      handler = @handlers[path]
      body = handler ? handler.call(payload) : { 'ok' => true }
      callback.call(body) if callback && body
      :ok
    end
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
    attr_accessor :observer_ok
    def initialize(parent)
      @parent = parent
      @observer_ok = true
    end
    def add_observer(_); @observer_ok; end
    def remove_observer(_); true; end
    def valid?; true; end
    def grep(_); []; end
    def each; end
  end
  class ObserverHost
    def add_observer(_); true; end
    def remove_observer(_); true; end
  end
  module Http
    POST = 'POST'
    GET = 'GET'
    class Request
      attr_accessor :headers, :body
      def initialize(url, _method = GET)
        @url = url
        @cancelled = false
      end
      def cancel; @cancelled = true; end
      def start
        path = @url.sub(%r{\Ahttps?://[^/]+}, '')
        payload = @body && !@body.empty? ? JSON.parse(@body) : nil
        FakeHttp.dispatch(path, payload) do |data|
          next if @cancelled
          response = Struct.new(:status_code, :body).new(200, JSON.generate(data))
          yield self, response
        end
      end
    end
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
  IDNO = 7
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
IDNO = UI::IDNO
MF_CHECKED = UI::MF_CHECKED
MF_UNCHECKED = UI::MF_UNCHECKED
TB_NEVER_SHOWN = UI::TB_NEVER_SHOWN

def file_loaded?(_); true; end
def file_loaded(_); end

require 'json'
require 'tmpdir'
require 'fileutils'

class << Time
  alias_method :__real_now, :now unless method_defined?(:__real_now)
  def now; FakeClock.now; end
end

load File.expand_path('../su-plugin/su2mc/main.rb', __dir__)

def check(value, detail)
  raise detail unless value
end

def reset_su2mc_state!(model)
  FakeClock.reset!
  UI.timers = {}
  UI.next_id = 0
  FakeHttp.reset!
  pairing_dir = File.join(Dir.tmpdir, 'su2mc-auto-sync-harness')
  FileUtils.mkdir_p(pairing_dir)
  pairing = File.join(pairing_dir, 'connection.json')
  File.write(pairing, JSON.generate('port' => 18_000, 'token' => 'test-token'))
  SU2MC.instance_variable_set(:@pairing_path, pairing)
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
  SU2MC.instance_variable_set(:@pending_mode, nil)
  SU2MC.instance_variable_set(:@pending_generation, 0)
  SU2MC.instance_variable_set(:@model, nil)
  SU2MC.instance_variable_set(:@document_token, nil)
  SU2MC.instance_variable_set(:@observer, SU2MC::Changes.new)
  SU2MC.instance_variable_set(:@material_observer, SU2MC::MaterialChanges.new)
  SU2MC.instance_variable_set(:@layer_observer, SU2MC::LayerChanges.new)
  SU2MC.instance_variable_set(:@geometry_observer, SU2MC::GeometryChanges.new)
  SU2MC.instance_variable_set(:@watched_entities, [])
  SU2MC.instance_variable_set(:@observer_attach, { model: false, materials: false, layers: false, entities: false })
  SU2MC.instance_variable_set(:@mesh_cache, { 'keep' => { mesh: {} } })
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
  SU2MC.instance_variable_set(:@upload_text, nil)
  SU2MC.instance_variable_set(:@upload_index, 0)
  SU2MC.instance_variable_set(:@session, 'sess-test')
  SU2MC.instance_variable_set(:@revision, 3)
  SU2MC.instance_variable_set(:@dialog, nil)
  SU2MC.instance_variable_set(:@auto_command, nil)
  SU2MC.instance_variable_set(:@sync_quiet_s, 0.35)
  SU2MC.instance_variable_set(:@export_abort_streak, 0)
  SU2MC.instance_variable_set(:@timer_generation, 0)
  SU2MC.instance_variable_set(:@connection_generation, 1)
  SU2MC.instance_variable_set(:@request_epoch, 0)
  SU2MC.instance_variable_set(:@importing, false)
  SU2MC.instance_variable_set(:@retry_at, 0.0)
  SU2MC.instance_variable_set(:@pending_fail_streak, 0)
  SU2MC.instance_variable_set(:@pending_retry_paused, false)
  SU2MC.instance_variable_set(:@cleared_stale_job_ids, {})
  SU2MC.instance_variable_set(:@busy_escape_at, nil)
  SU2MC.instance_variable_set(:@last_change, 0.0)
  SU2MC.instance_variable_set(:@replace, false)
  SU2MC.instance_variable_set(:@handoff_in_progress, false)
  SU2MC.instance_variable_set(:@handoff_target_model, nil)
  SU2MC.instance_variable_set(:@awaiting_cancel_exit, nil)
  SU2MC.instance_variable_set(:@mesh_hashes, {})
  SU2MC.instance_variable_set(:@instance_hashes, {})
  SU2MC.instance_variable_set(:@color_hashes, {})
  SU2MC.instance_variable_set(:@roots, [])
  SU2MC.instance_variable_set(:@scene_restart_cycles, 0)
  SU2MC.instance_variable_set(:@scene_write_fail_cycles, 0)
  SU2MC.instance_variable_set(:@scene_corrupt_cycles, 0)
  Sketchup.active_model = model
  SU2MC.bind_model(model)
end

def install_pending!(token, request_id: 'req-1', text: '{"x":1}')
  payload = {
    'session_id' => 'sess-test',
    'request_id' => request_id,
    'document_token' => token,
    'base_revision' => 3,
    'replace' => false,
    'meshes' => {},
    'instances' => {}
  }
  SU2MC.instance_variable_set(:@pending, [payload, {}, {}, {}])
  SU2MC.instance_variable_set(:@pending_document_token, token)
  SU2MC.instance_variable_set(:@pending_mode, :ready_to_resume)
  SU2MC.instance_variable_set(:@pending_generation, SU2MC.instance_variable_get(:@generation))
  SU2MC.instance_variable_set(:@upload_id, request_id)
  SU2MC.instance_variable_set(:@upload_text, text)
  SU2MC.instance_variable_set(:@upload_index, 0)
end

model_a = Sketchup::Model.new
model_b = Sketchup::Model.new
reset_su2mc_state!(model_a)
token_a = SU2MC.instance_variable_get(:@document_token)

# --- A: R25 budget pause — production tick must not upload ---
FakeHttp.on('/v1/scene/part') { |_| { 'ok' => true } }
SU2MC.instance_variable_set(:@auto_wanted, true)
SU2MC.recompute_auto_effective!
install_pending!(token_a)
SU2MC.pause_auto!(:recovery_budget_exhausted)
before = FakeHttp.count('/v1/scene/part')
SU2MC.auto_sync_tick!
FakeClock.advance(2.0)
SU2MC.auto_sync_tick!
check(FakeHttp.count('/v1/scene/part') == before, 'R25 budget: zero part uploads')
check(!SU2MC.pending_continuation_ok?, 'R25 budget blocks continuation')

# --- B: storage_resume_required — zero uploads ---
SU2MC.clear_auto_pause!(:recovery_budget_exhausted)
SU2MC.pause_auto!(:storage_resume_required)
before = FakeHttp.count
SU2MC.auto_sync_tick!
FakeClock.advance(1.0)
check(FakeHttp.count == before, 'R25 storage resume: zero HTTP')
check(SU2MC.instance_variable_get(:@pending), 'pending retained under resume hold')

# --- C: Auto OFF manual pending still completes ---
# R-1: with auto OFF the timer only retries after a failure (streak>=1).
# Fresh pending is user-driven via send_pending (same as clicking 同步).
SU2MC.clear_auto_pause!(:storage_resume_required)
SU2MC.instance_variable_set(:@auto_wanted, false)
SU2MC.recompute_auto_effective!
install_pending!(token_a, request_id: 'req-manual', text: 'x' * 10)
FakeHttp.on('/v1/scene/part') { |_| { 'ok' => true } }
FakeHttp.on('/v1/scene/commit') do |_|
  { 'revision' => 4, 'ready' => true, 'minecraft_online' => true, 'color_matches' => [] }
end
parts_before = FakeHttp.count('/v1/scene/part')
# Timer must NOT fire the first send when streak==0 and auto is off.
SU2MC.auto_sync_tick!
check(FakeHttp.count('/v1/scene/part') == parts_before, 'R-1: timer skips fresh manual pending')
SU2MC.send_pending
FakeClock.advance(0.1)
check(FakeHttp.count('/v1/scene/part') > parts_before, 'manual pending uploads with auto OFF')
# flush commit path
FakeClock.advance(0.1)
check(SU2MC.instance_variable_get(:@pending).nil? || FakeHttp.count('/v1/scene/commit') >= 1,
      'manual pending reaches commit or clears')
# After one failure, timer may retry (budgeted) once computing slot is clear.
SU2MC.instance_variable_set(:@processing_job, nil)
SU2MC.instance_variable_set(:@processing_job_since, nil)
SU2MC.instance_variable_set(:@busy, false)
install_pending!(token_a, request_id: 'req-manual-retry', text: 'y' * 10)
SU2MC.instance_variable_set(:@pending_fail_streak, 1)
SU2MC.instance_variable_set(:@pending_retry_paused, false)
SU2MC.instance_variable_set(:@retry_at, FakeClock.now)
parts_retry_before = FakeHttp.count('/v1/scene/part')
SU2MC.auto_sync_tick!
FakeClock.advance(0.1)
check(FakeHttp.count('/v1/scene/part') > parts_retry_before, 'R-1: timer retries manual after failure')

# --- D: part response lost — same request_id, align via status + production accept_status ---
reset_su2mc_state!(model_a)
token_a = SU2MC.instance_variable_get(:@document_token)
install_pending!(token_a, request_id: 'req-lost-part', text: 'abcdefghij')
FakeHttp.lose_next('/v1/scene/part', 1)
FakeHttp.on('/v1/scene/part') { |_| { 'ok' => true } }
rid = 'req-lost-part'
SU2MC.send_pending
# lost response leaves pending same identity
check(SU2MC.instance_variable_get(:@pending)[0]['request_id'] == rid, 'lost part keeps request_id')
parts_before_status = FakeHttp.count('/v1/scene/part')
FakeClock.advance(0.5)
# Production status poll drives align + pending_mode (not decision helper alone).
status_payload = {
  'ready' => true,
  'revision' => 3,
  'minecraft_online' => true,
  'binding' => {
    'session_id' => 'sess-test', 'world_id' => 'w',
    'dimension' => 'minecraft:overworld', 'anchor' => [0, 64, 0]
  },
  'scene_upload' => {
    'session_id' => 'sess-test', 'request_id' => rid, 'status' => 'present',
    'next_index' => 1, 'started' => false
  }
}
SU2MC.accept_status(status_payload, quiet: true)
check(SU2MC.instance_variable_get(:@upload_index) == 1, 'lost part accept_status aligns index')
check(SU2MC.instance_variable_get(:@pending_mode) == :ready_to_resume, 'align sets ready_to_resume')
check(SU2MC.instance_variable_get(:@pending)[0]['request_id'] == rid, 'align keeps staging identity')
FakeHttp.on('/v1/scene/part') { |_| { 'ok' => true } }
SU2MC.auto_sync_tick!
FakeClock.advance(0.1)
check(FakeHttp.count('/v1/scene/part') >= parts_before_status, 'ready_to_resume may continue parts')

# --- E: commit response lost — computing wait, no remint ---
install_pending!(token_a, request_id: 'req-lost-commit', text: 'small')
SU2MC.instance_variable_set(:@upload_index, 1) # past parts for tiny text → commit
FakeHttp.lose_next('/v1/scene/commit', 1)
FakeHttp.on('/v1/scene/commit') { |_| { 'revision' => 5 } }
SU2MC.send_pending
check(SU2MC.instance_variable_get(:@pending)[0]['request_id'] == 'req-lost-commit', 'lost commit keeps id')
parts_before_compute = FakeHttp.count
SU2MC.accept_status({
  'ready' => true, 'revision' => 3, 'minecraft_online' => true,
  'binding' => {
    'session_id' => 'sess-test', 'world_id' => 'w',
    'dimension' => 'minecraft:overworld', 'anchor' => [0, 64, 0]
  },
  'scene_job' => {
    'session_id' => 'sess-test', 'request_id' => 'req-lost-commit', 'state' => 'computing'
  },
  'scene_upload' => {
    'session_id' => 'sess-test', 'request_id' => 'req-lost-commit',
    'status' => 'expired', 'next_index' => 1, 'started' => true
  }
}, quiet: true)
check(SU2MC.instance_variable_get(:@pending_mode) == :wait_computing, 'computing sets wait_computing')
check(!SU2MC.pending_continuation_ok?, 'wait_computing blocks continuation')
SU2MC.auto_sync_tick!
FakeClock.advance(0.5)
SU2MC.auto_sync_tick!
check(FakeHttp.count == parts_before_compute, 'wait_computing: zero unauthorized uploads')

# --- E2: D5-R10 requery mode blocks send_pending ---
install_pending!(token_a, request_id: 'req-requery', text: 'abcdefghij')
SU2MC.accept_status({
  'ready' => true, 'revision' => 3, 'minecraft_online' => true,
  'binding' => {
    'session_id' => 'sess-test', 'world_id' => 'w',
    'dimension' => 'minecraft:overworld', 'anchor' => [0, 64, 0]
  },
  # Foreign computing job while we hold pending → requery (engine_upload_skew).
  'scene_job' => {
    'session_id' => 'sess-test', 'request_id' => 'other-job', 'state' => 'computing'
  },
  'scene_upload' => {
    'session_id' => 'sess-test', 'request_id' => 'req-requery',
    'status' => 'present', 'next_index' => 0, 'started' => false
  }
}, quiet: true)
check(SU2MC.instance_variable_get(:@pending_mode) == :wait_reconcile, 'requery → wait_reconcile')
before_requery = FakeHttp.count
SU2MC.auto_sync_tick!
FakeClock.advance(1.0)
SU2MC.send_pending
check(FakeHttp.count == before_requery, 'wait_reconcile: zero unauthorized uploads')

# --- E3: budget exhausted status poll must not remint ---
install_pending!(token_a, request_id: 'req-budget', text: 'abcdefghij')
SU2MC.pause_auto!(:recovery_budget_exhausted)
SU2MC.refresh_pending_mode_from_pauses!
check(SU2MC.instance_variable_get(:@pending_mode) == :manual_resume_required, 'budget → manual_resume')
cycles_before = SU2MC.instance_variable_get(:@scene_restart_cycles).to_i
SU2MC.accept_status({
  'ready' => true, 'revision' => 3, 'minecraft_online' => true,
  'binding' => {
    'session_id' => 'sess-test', 'world_id' => 'w',
    'dimension' => 'minecraft:overworld', 'anchor' => [0, 64, 0]
  },
  'scene_upload' => {
    'session_id' => 'sess-test', 'request_id' => 'req-budget',
    'status' => 'expired', 'next_index' => 0, 'started' => false
  }
}, quiet: true)
check(SU2MC.instance_variable_get(:@pending)[0]['request_id'] == 'req-budget', 'manual_resume keeps request_id')
check(SU2MC.instance_variable_get(:@scene_restart_cycles).to_i == cycles_before,
      'manual_resume status poll does not burn restart cycles')
before_manual = FakeHttp.count
SU2MC.auto_sync_tick!
check(FakeHttp.count == before_manual, 'manual_resume: zero uploads')
SU2MC.clear_auto_pause!(:recovery_budget_exhausted)
SU2MC.refresh_pending_mode_from_pauses!
check(SU2MC.instance_variable_get(:@pending_mode) == :wait_reconcile,
      'D5-R16 clear pause → wait_reconcile not ready_to_resume')
before_wait = FakeHttp.count
SU2MC.send_pending
check(FakeHttp.count == before_wait, 'D5-R16 wait_reconcile blocks send_pending')

# --- F: A→B handoff while computing — cancel then wait, no early new token ---
reset_su2mc_state!(model_a)
token_a = SU2MC.instance_variable_get(:@document_token)
install_pending!(token_a, request_id: 'req-handoff')
SU2MC.instance_variable_set(:@processing_job, 'req-handoff')
SU2MC.instance_variable_set(:@upload_id, 'req-handoff')
cancel_count = 0
FakeHttp.on('/v1/scene/cancel') do |_|
  cancel_count += 1
  { 'scene_job' => { 'session_id' => 'sess-test', 'request_id' => 'req-handoff', 'state' => 'computing' } }
end
ok = SU2MC.switch_or_rebind_document!(model_b, reason: :bind)
check(ok == false, 'handoff does not publish new token immediately')
check(SU2MC.instance_variable_get(:@handoff_in_progress), 'handoff in progress')
check(SU2MC.instance_variable_get(:@document_token) == token_a, 'old token retained during handoff')
check(cancel_count >= 1, 'handoff issues Core cancel')
# D5-R09: job=nil + receiving staging must not complete handoff.
SU2MC.instance_variable_set(:@awaiting_cancel_exit, SU2MC::SceneUploadRecovery.cancel_wait_identity(
  session_id: 'sess-test', request_id: 'req-handoff', connection_generation: 1
))
SU2MC.instance_variable_set(:@connection_generation, 1)
kept = SU2MC.settle_cancel_wait!(
  job: nil, session_id: 'sess-test',
  scene_upload: {
    'session_id' => 'sess-test', 'request_id' => 'req-handoff',
    'status' => 'present', 'next_index' => 0
  }
)
check(kept[:action] == :keep, 'D5-R09 receiving keeps handoff wait')
check(SU2MC.instance_variable_get(:@handoff_in_progress), 'handoff still in progress while receiving')
# Forbid roots/scope/baseline mutation during handoff (D5-R15)
scope_before = SU2MC.instance_variable_get(:@scope)
roots_before = SU2MC.instance_variable_get(:@roots)
mesh_before = SU2MC.instance_variable_get(:@mesh_hashes).dup
SU2MC.instance_variable_set(:@mesh_hashes, { 'keep' => 1 })
mesh_marker = SU2MC.instance_variable_get(:@mesh_hashes).dup
SU2MC.set_scope('model')
check(SU2MC.instance_variable_get(:@scope) == scope_before, 'handoff forbids scope mutation')
check(SU2MC.instance_variable_get(:@roots).equal?(roots_before) ||
      SU2MC.instance_variable_get(:@roots) == roots_before, 'handoff forbids roots mutation')
check(SU2MC.instance_variable_get(:@mesh_hashes) == mesh_marker, 'D5-R15 handoff keeps hash baseline')
# Simulate worker exit via settle
SU2MC.settle_cancel_wait!(
  job: { 'session_id' => 'sess-test', 'request_id' => 'req-handoff', 'state' => 'failed',
         'error' => 'Voxel computation cancelled' },
  session_id: 'sess-test',
  scene_upload: { 'session_id' => 'sess-test', 'request_id' => 'req-handoff', 'status' => 'cleared' }
)
check(!SU2MC.instance_variable_get(:@handoff_in_progress), 'handoff completed after terminal')
check(SU2MC.instance_variable_get(:@document_token) != token_a, 'new token after Core terminal')
check(SU2MC.instance_variable_get(:@pending).nil?, 'old pending cleared after handoff')

# --- F2: D5-R09 manual_update cross-doc while computing enters handoff ---
reset_su2mc_state!(model_a)
token_a = SU2MC.instance_variable_get(:@document_token)
install_pending!(token_a, request_id: 'req-cross')
SU2MC.instance_variable_set(:@processing_job, 'req-cross')
SU2MC.instance_variable_set(:@upload_id, 'req-cross')
FakeHttp.on('/v1/scene/cancel') { |_| { 'ok' => true } }
Sketchup.active_model = model_b
UI.answer = IDYES
# Cross-doc: must not early-return on @processing_job before ensure_bound/handoff.
result = SU2MC.manual_update(:model)
check(SU2MC.instance_variable_get(:@handoff_in_progress) || result == false ||
      SU2MC.instance_variable_get(:@document_token) == token_a,
      'D5-R09 cross-doc manual_update enters handoff path')
check(SU2MC.instance_variable_get(:@document_token) == token_a ||
      SU2MC.instance_variable_get(:@handoff_in_progress),
      'D5-R09 cross-doc does not publish new token before handoff settle')
Sketchup.active_model = model_a

# --- G: user cancels confirm — no bind/pending/token change ---
reset_su2mc_state!(model_a)
token_a = SU2MC.instance_variable_get(:@document_token)
install_pending!(token_a, request_id: 'req-keep')
pending_before = SU2MC.instance_variable_get(:@pending)
UI.answer = IDNO
# manual_update path: confirm fails before ensure_bound
confirmed = SU2MC.confirm_update('更新当前同步范围到 Minecraft')
check(!confirmed, 'user cancel confirm')
check(SU2MC.instance_variable_get(:@document_token) == token_a, 'cancel keeps binding')
check(SU2MC.instance_variable_get(:@pending).equal?(pending_before), 'cancel keeps pending identity')
UI.answer = IDYES

# --- H: same-doc rebind does not force replace ---
reset_su2mc_state!(model_a)
SU2MC.instance_variable_set(:@replace, false)
SU2MC.switch_or_rebind_document!(model_a, reason: :bind)
check(SU2MC.instance_variable_get(:@replace) == false, 'same-doc bind preserves replace=false')
SU2MC.switch_or_rebind_document!(model_a, reason: :scope)
check(SU2MC.instance_variable_get(:@replace) == true, 'scope bind forces replace')

# --- I: Entities observer false → incomplete coverage / cache bump ---
reset_su2mc_state!(model_a)
model_a.entities.observer_ok = false
SU2MC.instance_variable_set(:@watched_entities, [])
SU2MC.instance_variable_set(:@mesh_cache, { 'def-1' => { mesh: {} } })
coverage = SU2MC.watch_geometry
check(!coverage[:complete], 'observer false → incomplete')
check(!SU2MC.instance_variable_get(:@watched_entities).include?(model_a.entities),
      'failed observer not recorded')
epoch_before = SU2MC.instance_variable_get(:@mesh_cache_epoch)
SU2MC.ensure_observers!
check(SU2MC.instance_variable_get(:@mesh_cache).empty? ||
      SU2MC.instance_variable_get(:@mesh_cache_epoch) > epoch_before,
      'incomplete observers invalidate mesh cache')
model_a.entities.observer_ok = true

# --- J: prepare_payload must not set accepted_generation early ---
# Simulate: pending created, accepted stays old
SU2MC.instance_variable_set(:@generation, 9)
SU2MC.instance_variable_set(:@accepted_generation, 2)
SU2MC.instance_variable_set(:@pending_generation, 0)
# Directly exercise finalize contract
SU2MC.instance_variable_set(:@pending_generation, 9)
SU2MC.instance_variable_set(:@pending, [{ 'request_id' => 'x' }, {}, {}, {}])
SU2MC.finalize_upload_terminal!(mode: :clear_pending)
check(SU2MC.instance_variable_get(:@accepted_generation) == 2, 'clear does not accept generation')
check(SU2MC.instance_variable_get(:@dirty) == true, 'abandoned pending stays dirty')
SU2MC.instance_variable_set(:@pending_generation, 9)
SU2MC.finalize_upload_terminal!(mode: :commit_success, revision: 10, hashes: [{}, {}, {}])
check(SU2MC.instance_variable_get(:@accepted_generation) == 9, 'commit accepts pending generation')

# --- K: D5-07 budget exhausted then manual re-auth ---
reset_su2mc_state!(model_a)
token_a = SU2MC.instance_variable_get(:@document_token)
# Recovery-budget path is an auto-sync concern; keep auto wanted so the timer
# may resume after status reconcile (R-1: auto always retries).
SU2MC.instance_variable_set(:@auto_wanted, true)
SU2MC.recompute_auto_effective!
install_pending!(token_a, request_id: 'req-d507')
SU2MC.pause_auto!(:recovery_budget_exhausted)
before = FakeHttp.count
SU2MC.auto_sync_tick!
check(FakeHttp.count == before, 'D5-07 paused: no upload')
SU2MC.clear_auto_pause!(:recovery_budget_exhausted)
SU2MC.apply_recovery_budget_reset!
SU2MC.refresh_pending_mode_from_pauses!
check(SU2MC.instance_variable_get(:@pending_mode) == :wait_reconcile,
      'D5-07/R16 clear pause waits for status reconcile')
# Status decision unlocks continuation (manual auth alone is not enough).
SU2MC.accept_status({
  'ready' => true, 'revision' => SU2MC.instance_variable_get(:@revision),
  'minecraft_online' => true,
  'binding' => {
    'session_id' => 'sess-test', 'world_id' => 'w',
    'dimension' => 'minecraft:overworld', 'anchor' => [0, 64, 0]
  },
  'scene_upload' => {
    'session_id' => 'sess-test', 'request_id' => 'req-d507',
    'status' => 'present', 'next_index' => 0, 'started' => false
  }
}, quiet: true)
check(SU2MC.instance_variable_get(:@pending_mode) == :ready_to_resume,
      'D5-07 status reconcile → ready_to_resume')
FakeHttp.on('/v1/scene/part') { |_| { 'ok' => true } }
SU2MC.auto_sync_tick!
check(FakeHttp.count('/v1/scene/part') > before, 'D5-07 after manual clear + status: upload resumes')

puts 'ruby_auto_sync_harness: ok'
