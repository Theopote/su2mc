# frozen_string_literal: true
require 'fileutils'
require 'socket'

module SU2MC
  # All paths are passed as separate argv entries; never construct a shell command.
  module Service
    def self.available_port
      socket = TCPServer.new('127.0.0.1', 0)
      socket.addr[1]
    ensure
      socket&.close
    end
    def self.port_available?(port)
      socket = TCPServer.new('127.0.0.1', port)
      socket.close
      true
    rescue StandardError
      false
    end
    def self.source
      bundled = File.join(__dir__, 'core')
      return bundled if File.file?(File.join(bundled, 'su2mc_core', 'server.py'))
      development = File.expand_path('../../core-server/src', __dir__)
      return development if File.file?(File.join(development, 'su2mc_core', 'server.py'))
      raise '核心文件缺失，请重新安装完整 SU2MC RBZ。'
    end

    def self.python
      chosen = Sketchup.read_default('SU2MC', 'python', '').to_s
      candidates = [chosen, File.expand_path('../../venv/Scripts/pythonw.exe', __dir__)]
      local = ENV['LOCALAPPDATA']
      candidates << File.join(local, 'Programs', 'Python', 'Python312', 'pythonw.exe') if local
      candidates << File.join(ENV.fetch('ProgramFiles', 'C:/Program Files'), 'Python312', 'pythonw.exe')
      executable = candidates.find { |path| !path.empty? && File.file?(path) }
      return [executable] if executable
      # Windows Python Launcher chooses the installed 3.12 interpreter.
      ['pyw.exe', '-3.12']
    end

    def self.launch(port = 28761, directory: nil)
      directory ||= File.join(ENV.fetch('USERPROFILE', Dir.home), '.su2mc')
      FileUtils.mkdir_p(directory)
      log = File.join(directory, 'core.log')
      stderr_log = File.join(directory, 'core-stderr.log')
      if File.file?(stderr_log) && File.size(stderr_log) > 2 * 1024 * 1024
        begin
          File.truncate(stderr_log, 0)
        rescue SystemCallError => e
          warn("[SU2MC] core-stderr.log truncate skipped: #{e.message}")
        end
      end
      pid = Process.spawn({'PYTHONPATH' => source, 'PYTHONUNBUFFERED' => '1'}, *python,
                          '-m', 'su2mc_core.server', '--port', port.to_s, '--data-dir', directory,
                          '--parent-pid', Process.pid.to_s, '--no-console-log',
                          out: [stderr_log, 'a'], err: [:child, :out], in: File::NULL,
                          chdir: source, new_pgroup: true)
      Process.detach(pid)
      {pid: pid, log: log, stderr_log: stderr_log}
    rescue Errno::ENOENT, Errno::EACCES, Errno::ENOEXEC
      raise '未找到 Python 3.12。在高级设置中选择 Python312 的 pythonw.exe，再重试。'
    end
  end
end
