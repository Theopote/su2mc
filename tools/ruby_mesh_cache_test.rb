# frozen_string_literal: true

require 'digest'
require 'json'
require_relative '../su-plugin/su2mc/incremental'

def check(value, detail)
  raise detail unless value
end

# Mirrors D4-R19 production: local key delete without global epoch bump.
class MeshStore
  attr_reader :epoch, :cache, :metrics

  def initialize
    @epoch = 0
    @cache = {}
    @metrics = { built: 0, reused: 0 }
  end

  def bump!(key = nil)
    if key
      @cache.delete(key)
    else
      @epoch += 1
      @cache.clear
    end
  end

  def collect(key, verts, tris, colors, force_full: false)
    if !force_full && (cached = @cache[key])
      @metrics[:reused] += 1
      return cached[:mesh]
    end
    mesh = { 'vertices' => verts, 'triangles' => tris, 'colors' => colors }
    @cache[key] = { mesh: mesh } unless force_full
    @metrics[:built] += 1
    mesh
  end
end

store = MeshStore.new
100.times { |i| store.collect("definition-#{i}", [[i, 0, 0]], [[0, 0, 0]], [nil]) }
check(store.metrics[:built] == 100, 'seed 100 defs')
store.metrics[:built] = 0
store.metrics[:reused] = 0

# Edit one definition only.
store.bump!('definition-7')
100.times { |i| store.collect("definition-#{i}", [[i, 0, 0]], [[0, 0, 0]], [nil]) }
check(store.metrics[:built] == 1, "only one rebuild built=#{store.metrics[:built]}")
check(store.metrics[:reused] >= 99, "siblings reused reused=#{store.metrics[:reused]}")

# Global invalidate rebuilds all.
store.bump!
store.metrics[:built] = 0
store.collect('definition-0', [[0, 0, 0]], [[0, 0, 0]], [nil])
check(store.metrics[:built] == 1, 'after global clear must rebuild')

# Incremental instance-only still holds.
cached = { 'vertices' => [[0, 1, 0]], 'triangles' => [[0, 0, 0]], 'colors' => [nil] }
meshes = { 'd1' => cached }
instances_a = { 'p/1' => { 'mesh_id' => 'd1', 'transform' => [1] * 16, 'color' => nil } }
instances_b = { 'p/1' => { 'mesh_id' => 'd1', 'transform' => [2] * 16, 'color' => nil } }
mh = { 'd1' => Digest::SHA256.hexdigest(JSON.generate(cached.reject { |k, _| k == 'colors' })) }
ch = { 'd1' => Digest::SHA256.hexdigest(JSON.generate(cached['colors'])) }
ih_a = instances_a.transform_values { |v| Digest::SHA256.hexdigest(JSON.generate(v)) }
ih_b = instances_b.transform_values { |v| Digest::SHA256.hexdigest(JSON.generate(v)) }
geo, colors, inst, deleted = SU2MC::Incremental.changes(
  meshes, instances_b, mh, ch, ih_b, mh, ch, ih_a, replace: false
)
check(geo.empty? && colors.empty? && !inst.empty? && deleted.empty?, 'instance-only patch')

puts 'ruby_mesh_cache_test: ok'
