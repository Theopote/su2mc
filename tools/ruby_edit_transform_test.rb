# frozen_string_literal: true

# E30-D4.2 D4-R12: world-space geometry consistency for edit-context adjustment.
# Pure-math stand-in for SketchUp edit_transform / active_entities behavior.
# Live SketchUp coordinate behavior remains NOT RUN in acceptance.

def check(value, detail)
  raise detail unless value
end

# 4x4 column-major matrices (SketchUp-style), multiply as M * N.
module Mat
  module_function

  def identity
    [1.0, 0, 0, 0, 0, 1.0, 0, 0, 0, 0, 1.0, 0, 0, 0, 0, 1.0]
  end

  def mul(a, b)
    out = Array.new(16, 0.0)
    4.times do |c|
      4.times do |r|
        out[c * 4 + r] =
          a[0 * 4 + r] * b[c * 4 + 0] +
          a[1 * 4 + r] * b[c * 4 + 1] +
          a[2 * 4 + r] * b[c * 4 + 2] +
          a[3 * 4 + r] * b[c * 4 + 3]
      end
    end
    out
  end

  def invert_affine(m)
    # Invert column-major affine 4x4 with last row [0,0,0,1] (SketchUp-style).
    # Linear block is columns 0..2 / rows 0..2 stored as m[c*4+r].
    a00, a01, a02 = m[0], m[4], m[8]
    a10, a11, a12 = m[1], m[5], m[9]
    a20, a21, a22 = m[2], m[6], m[10]
    det = a00 * (a11 * a22 - a12 * a21) -
          a01 * (a10 * a22 - a12 * a20) +
          a02 * (a10 * a21 - a11 * a20)
    raise 'singular' if det.abs < 1e-12
    inv00 = (a11 * a22 - a12 * a21) / det
    inv01 = (a02 * a21 - a01 * a22) / det
    inv02 = (a01 * a12 - a02 * a11) / det
    inv10 = (a12 * a20 - a10 * a22) / det
    inv11 = (a00 * a22 - a02 * a20) / det
    inv12 = (a02 * a10 - a00 * a12) / det
    inv20 = (a10 * a21 - a11 * a20) / det
    inv21 = (a01 * a20 - a00 * a21) / det
    inv22 = (a00 * a11 - a01 * a10) / det
    tx, ty, tz = m[12], m[13], m[14]
    ntx = -(inv00 * tx + inv01 * ty + inv02 * tz)
    nty = -(inv10 * tx + inv11 * ty + inv12 * tz)
    ntz = -(inv20 * tx + inv21 * ty + inv22 * tz)
    [
      inv00, inv10, inv20, 0.0,
      inv01, inv11, inv21, 0.0,
      inv02, inv12, inv22, 0.0,
      ntx, nty, ntz, 1.0
    ]
  end

  def xform(m, p)
    x = m[0] * p[0] + m[4] * p[1] + m[8] * p[2] + m[12]
    y = m[1] * p[0] + m[5] * p[1] + m[9] * p[2] + m[13]
    z = m[2] * p[0] + m[6] * p[1] + m[10] * p[2] + m[14]
    [x, y, z]
  end

  def translate(x, y, z)
    m = identity
    m[12] = x; m[13] = y; m[14] = z
    m
  end

  def scale(sx, sy, sz)
    m = identity
    m[0] = sx; m[5] = sy; m[10] = sz
    m
  end

  def rotate_z(deg)
    rad = deg * Math::PI / 180.0
    c = Math.cos(rad); s = Math.sin(rad)
    m = identity
    m[0] = c; m[1] = s; m[4] = -s; m[5] = c
    m
  end

  def mirror_x
    scale(-1.0, 1.0, 1.0)
  end

  def close?(a, b, eps = 1e-6)
    a.zip(b).all? { |u, v| (u - v).abs <= eps }
  end
end

# Production formula (main.rb collect_definition):
# adjustment = edit_inverse when definition.entities == active_entities else I
# transform_out = parent_transform * adjustment.inverse   (for instances of that def)
# vertex_out = point.transform(adjustment)
def export_world_verts(local_verts, instance_transform, edit_transform, editing:)
  adjustment = editing ? Mat.invert_affine(edit_transform) : Mat.identity
  # Production: transform = transform * adjustment.inverse; verts = point.transform(adjustment).
  # World = (T * adj.inv) * (adj * local) = T * local when inverses match.
  transform = Mat.mul(instance_transform, Mat.invert_affine(adjustment))
  local_verts.map do |p|
    adjusted = Mat.xform(adjustment, p)
    Mat.xform(transform, adjusted)
  end
end

def world_without_edit(local_verts, instance_transform)
  local_verts.map { |p| Mat.xform(instance_transform, p) }
end

local = [[1.0, 0.0, 0.0], [1.0, 2.0, 0.0], [0.0, 2.0, 0.0]] # L-shape-ish

# Top-level group / identity edit
t_id = Mat.identity
w0 = world_without_edit(local, t_id)
w0e = export_world_verts(local, t_id, Mat.identity, editing: true)
check(w0.zip(w0e).all? { |a, b| Mat.close?(a, b) }, 'top-level edit context must match world')

# Shared definition: instance A (editing), B rotated, C mirrored — same local mesh.
inst_a = Mat.translate(10, 0, 0)
inst_b = Mat.mul(Mat.translate(0, 10, 0), Mat.rotate_z(45))
inst_c = Mat.mul(Mat.translate(0, 0, 10), Mat.mirror_x)
edit_a = inst_a # SketchUp edit_transform ≈ path transform into A

# When editing A, mesh verts are in edit space; formula must still place A/B/C correctly
# relative to their instance transforms when adjustment cancels edit frame.
wa = export_world_verts(local, inst_a, edit_a, editing: true)
wb = export_world_verts(local, inst_b, edit_a, editing: true)
wc = export_world_verts(local, inst_c, edit_a, editing: true)
check(wa.zip(world_without_edit(local, inst_a)).all? { |a, b| Mat.close?(a, b) }, 'shared A world stable while editing A')
check(wb.zip(world_without_edit(local, inst_b)).all? { |a, b| Mat.close?(a, b) }, 'shared B rotated world stable while editing A')
check(wc.zip(world_without_edit(local, inst_c)).all? { |a, b| Mat.close?(a, b) }, 'shared C mirrored world stable while editing A')

# Nested path: root * mid * leaf
root = Mat.translate(5, 0, 0)
mid = Mat.mul(Mat.rotate_z(30), Mat.scale(2.0, 1.0, 1.0))
leaf = Mat.translate(0, 3, 0)
nested = Mat.mul(Mat.mul(root, mid), leaf)
wn = export_world_verts(local, nested, nested, editing: true)
check(wn.zip(world_without_edit(local, nested)).all? { |a, b| Mat.close?(a, b) }, '3-level nest world stable in edit')

# Non-uniform scale
nu = Mat.mul(Mat.translate(1, 2, 3), Mat.scale(2.0, 0.5, 1.5))
wnu = export_world_verts(local, nu, nu, editing: true)
check(wnu.zip(world_without_edit(local, nu)).all? { |a, b| Mat.close?(a, b) }, 'non-uniform scale world stable')

# Exit edit (editing: false) trivial identity
w_exit = export_world_verts(local, inst_b, edit_a, editing: false)
check(w_exit.zip(world_without_edit(local, inst_b)).all? { |a, b| Mat.close?(a, b) }, 'exit edit uses identity adjustment')

puts 'ruby_edit_transform_test: ok (formula retained; live SketchUp NOT RUN)'
