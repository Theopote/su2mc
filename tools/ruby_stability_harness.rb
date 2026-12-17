# frozen_string_literal: true

# E30-D5.3 D5-T02: repeatable Ruby stability counters under FakeClock + Fake HTTP.
# Records pending/mesh/observer/HTTP duplicate growth across incremental sync cycles.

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
    def count(path = nil)
      return @log.length if path.nil?
      @log.count { |e| e[:path] == path }
    end
    def request_ids(path)
      @log.select { |e| e[:path] == path }.map { |e|
        p = e[:payload]
        p.is_a?(Hash) ? (p['request_id'] || p[:request_id]) : nil
      }.compact
    end
    def dispatch(path, payload, &callback)
      @log << { path: path, payload: payload }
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
    def remove_observer(_); end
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
    def close; end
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
          timers[id] = t.merge(at: FakeClock.now + t[:delay]) if t[:repeat]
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
require 'set'
require 'securerandom'

# FakeClock returns Float; keep Time.at-compatible objects for retry_at comparisons.
class FakeTime
  include Comparable
  attr_reader :to_f
  def initialize(t); @to_f = t.to_f; end
  def +(other); FakeTime.new(@to_f + other.to_f); end
  def -(other); @to_f - other.to_f; end
  def <=>(other)
    other_f = other.respond_to?(:to_f) ? other.to_f : other
    @to_f <=> other_f.to_f
  end
  def to_i; @to_f.to_i; end
end

class << Time
  alias_method :__real_now, :now unless method_defined?(:__real_now)
  alias_method :__real_at, :at unless method_defined?(:__real_at)
  def now; FakeTime.new(FakeClock.now); end
  def at(*args)
    return FakeTime.new(args.first.to_f) if args.length == 1
    __real_at(*args)
  end
end

load File.expand_path('../su-plugin/su2mc/main.rb', __dir__)

def check(value, detail)
  raise detail unless value
end

def reset_state!(model)
  FakeClock.reset!
  UI.timers = {}
  UI.next_id = 0
  FakeHttp.reset!
  pairing_dir = File.join(Dir.tmpdir, 'su2mc-stability-harness')
  FileUtils.mkdir_p(pairing_dir)
  pairing = File.join(pairing_dir, 'connection.json')
  File.write(pairing, JSON.generate('port' => 18_000, 'token' => 'test-token-stability'))
  SU2MC.instance_variable_set(:@pairing_path, pairing)
  SU2MC.instance_variable_set(:@auto_wanted, false)
  SU2MC.instance_variable_set(:@auto, false)
  SU2MC.instance_variable_set(:@auto_pause_reasons, Set.new)
  SU2MC.instance_variable_set(:@document_paused, false)
  SU2MC.instance_variable_set(:@sync_abort, false)
  SU2MC.instance_variable_set(:@storage_fault, false)
  SU2MC.instance_variable_set(:@connection_wanted, true)
  SU2MC.instance_variable_set(:@dirty, false)
  SU2MC.instance_variable_set(:@pending, nil)
  SU2MC.instance_variable_set(:@pending_document_token, nil)
  SU2MC.instance_variable_set(:@pending_mode, nil)
  SU2MC.instance_variable_set(:@pending_generation, 0)
  SU2MC.instance_variable_set(:@model, nil)
  SU2MC.instance_variable_set(:@document_token, nil)
  SU2MC.instance_variable_set(:@handoff_in_progress, false)
  SU2MC.instance_variable_set(:@mesh_cache, {})
  SU2MC.instance_variable_set(:@mesh_cache_epoch, 0)
  SU2MC.instance_variable_set(:@watched_entities, [])
  SU2MC.instance_variable_set(:@observer_attach, { model: false, materials: false, layers: false, entities: false })
  SU2MC.instance_variable_set(:@generation, 1)
  SU2MC.instance_variable_set(:@accepted_generation, 0)
  SU2MC.instance_variable_set(:@busy, false)
  SU2MC.instance_variable_set(:@exporting, false)
  SU2MC.instance_variable_set(:@starting, false)
  SU2MC.instance_variable_set(:@processing_job, nil)
  SU2MC.instance_variable_set(:@upload_id, nil)
  SU2MC.instance_variable_set(:@upload_text, nil)
  SU2MC.instance_variable_set(:@upload_index, 0)
  SU2MC.instance_variable_set(:@session, 'sess-stability')
  SU2MC.instance_variable_set(:@revision, 1)
  SU2MC.instance_variable_set(:@core_connected, true)
  SU2MC.instance_variable_set(:@scene_ready, true)
  SU2MC.instance_variable_set(:@scene_restart_cycles, 0)
  SU2MC.instance_variable_set(:@scene_corrupt_cycles, 0)
  SU2MC.instance_variable_set(:@scene_write_fail_cycles, 0)
  SU2MC.instance_variable_set(:@retry_at, 0.0)
  SU2MC.instance_variable_set(:@last_change, FakeClock.now)
  SU2MC.switch_or_rebind_document!(model, reason: :bind)
end

def install_pending!(token, request_id:, text:)
  payload = {
    'session_id' => 'sess-stability',
    'request_id' => request_id,
    'document_token' => token,
    'base_revision' => SU2MC.instance_variable_get(:@revision),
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

def snapshot_counters(label)
  {
    label: label,
    pending: SU2MC.instance_variable_get(:@pending) ? 1 : 0,
    mesh_cache: (SU2MC.instance_variable_get(:@mesh_cache) || {}).size,
    watched: (SU2MC.instance_variable_get(:@watched_entities) || []).size,
    http_total: FakeHttp.count,
    http_part: FakeHttp.count('/v1/scene/part'),
    http_commit: FakeHttp.count('/v1/scene/commit'),
    http_status: FakeHttp.count('/v1/status'),
    timers: (UI.timers || {}).size,
    restart_cycles: SU2MC.instance_variable_get(:@scene_restart_cycles).to_i
  }
end

model = Sketchup::Model.new
Sketchup.active_model = model
reset_state!(model)
token = SU2MC.instance_variable_get(:@document_token)

FakeHttp.on('/v1/scene/part') { |_| { 'ok' => true } }
FakeHttp.on('/v1/scene/commit') do |_|
  { 'revision' => SU2MC.instance_variable_get(:@revision).to_i + 1, 'ready' => true, 'minecraft_online' => true }
end
FakeHttp.on('/v1/status') do |_|
  {
    'ready' => true,
    'revision' => SU2MC.instance_variable_get(:@revision),
    'minecraft_online' => true,
    'binding' => {
      'session_id' => 'sess-stability', 'world_id' => 'w',
      'dimension' => 'minecraft:overworld', 'anchor' => [0, 64, 0]
    }
  }
end
FakeHttp.on('/v1/scene/cancel') { |_| { 'ok' => true } }

samples = []
cycles = 12
cycles.times do |i|
  rid = "stab-#{i}-#{SecureRandom.hex(4)}"
  install_pending!(token, request_id: rid, text: ('x' * (32 + i)))
  SU2MC.instance_variable_set(:@auto_wanted, i.even?)
  SU2MC.recompute_auto_effective!
  if i.odd?
    SU2MC.pause_auto!(:recovery_budget_exhausted)
    SU2MC.auto_sync_tick!
    FakeClock.advance(0.2)
    SU2MC.clear_auto_pause!(:recovery_budget_exhausted)
    SU2MC.refresh_pending_mode_from_pauses!
    # D5-R16: manual clear → wait_reconcile; status decision before send.
    SU2MC.accept_status({
      'ready' => true,
      'revision' => SU2MC.instance_variable_get(:@revision),
      'minecraft_online' => true,
      'binding' => {
        'session_id' => 'sess-stability', 'world_id' => 'w',
        'dimension' => 'minecraft:overworld', 'anchor' => [0, 64, 0]
      },
      'scene_upload' => {
        'session_id' => 'sess-stability', 'request_id' => rid,
        'status' => 'present', 'next_index' => 0, 'started' => false
      }
    }, quiet: true)
  end
  SU2MC.send_pending
  FakeClock.advance(0.05)
  UI.flush_due_timers!
  # Status poll + accept (archive switch stub via status only)
  SU2MC.accept_status({
    'ready' => true,
    'revision' => SU2MC.instance_variable_get(:@revision),
    'minecraft_online' => true,
    'binding' => {
      'session_id' => 'sess-stability', 'world_id' => 'w',
      'dimension' => 'minecraft:overworld', 'anchor' => [0, 64, 0]
    }
  }, quiet: true)
  FakeClock.advance(0.05)
  samples << snapshot_counters("cycle-#{i}")
end

early = samples[0, 3]
late = samples[-3, 3]
check(early && late && early.size == 3 && late.size == 3, 'need early/late samples')

avg = ->(key, rows) { rows.map { |r| r[key].to_f }.sum / rows.size }

# Mesh cache / observers stay bounded under steady load.
check(avg.call(:mesh_cache, late) <= avg.call(:mesh_cache, early) + 32, 'mesh_cache unbounded')
check(avg.call(:watched, late) <= avg.call(:watched, early) + 8, 'watched entities unbounded')
check(avg.call(:timers, late) <= 16, 'timer leak')
check(avg.call(:restart_cycles, late) <= avg.call(:restart_cycles, early) + 2, 'restart cycle burn')

# HTTP part/commit grow roughly with cycles, not exponentially; no duplicate request spam.
part_ids = FakeHttp.request_ids('/v1/scene/part')
dup_parts = part_ids.group_by(&:itself).values.count { |g| g.size > 4 }
check(dup_parts.zero?, "duplicate part request_id spam: #{dup_parts}")
check(FakeHttp.count('/v1/scene/part') <= cycles * 8, 'part upload count unbounded')
check(FakeHttp.count('/v1/scene/commit') <= cycles * 4, 'commit count unbounded')

# Reverse-import / archive stubs: status-only path must not remint.
before = FakeHttp.count
SU2MC.accept_status({
  'ready' => true,
  'revision' => SU2MC.instance_variable_get(:@revision),
  'minecraft_online' => true,
  'binding' => {
    'session_id' => 'sess-stability', 'world_id' => 'w',
    'dimension' => 'minecraft:overworld', 'anchor' => [0, 64, 0]
  },
  'scene_upload' => nil
}, quiet: true)
check(FakeHttp.count == before || FakeHttp.count('/v1/scene/part') == before,
      'status-only archive stub must not upload')

# Unload safety: disable/uninstall must stop timers so SketchUp does not keep ticking.
SU2MC.shutdown!
check(SU2MC.shut_down?, 'shutdown flag set')
check((UI.timers || {}).empty?, 'shutdown clears UI timers')
FakeClock.advance(2.0)
check((UI.timers || {}).empty?, 'no timer revival after shutdown')
SU2MC.auto_sync_tick!
SU2MC.poll_health

puts 'ruby_stability_harness: ok'
puts "cycles=#{cycles} parts=#{FakeHttp.count('/v1/scene/part')} commits=#{FakeHttp.count('/v1/scene/commit')}"
