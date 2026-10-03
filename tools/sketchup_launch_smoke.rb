# frozen_string_literal: true
# Isolated test of the actual Ruby launcher; it never uses the normal pairing file.
require 'sketchup.rb'
require 'json'
require 'socket'
require_relative '../su-plugin/su2mc/service'

module SU2MCLaunchSmoke
  OUT = File.expand_path('../.su2mc/sketchup-smoke/launcher', __dir__)
  def self.run
    listener = TCPServer.new('127.0.0.1', 0)
    port = listener.addr[1]
    listener.close
    launch = SU2MC::Service.launch(port, directory: OUT)
    deadline = Time.now + 15
    complete = false
    timer = nil
    finish = proc do |ok, detail|
      unless complete
        complete = true
        UI.stop_timer(timer) if timer
        File.write(File.join(OUT, 'result.json'), JSON.pretty_generate({ok: ok, detail: detail, ruby: RUBY_VERSION}))
        # Only the child created by this test is stopped.
        Process.kill('KILL', launch[:pid]) rescue nil
      end
    end
    timer = UI.start_timer(0.3, true) do
      if Time.now > deadline
        finish.call(false, 'Launcher HTTP readiness timeout')
        next
      end
      next if @pending || complete || !File.file?(File.join(OUT, 'connection.json'))
      pairing = JSON.parse(File.read(File.join(OUT, 'connection.json')))
      @pending = true
      @request = Sketchup::Http::Request.new("http://127.0.0.1:#{port}/v1/status")
      @request.headers = {'Authorization'=>"Bearer #{pairing['token']}", 'X-SU2MC-Client'=>'sketchup'}
      @request.start do |_request, response|
        @pending = false
        if response && response.status_code == 200
          data = JSON.parse(response.body)
          finish.call(data['protocol'] == 1 && data['binding'].nil?, 'Ruby Process.spawn pythonw + native HTTP passed')
        end
      end
    end
  rescue StandardError => error
    FileUtils.mkdir_p(OUT)
    File.write(File.join(OUT, 'result.json'), JSON.pretty_generate({ok: false, error: error.message}))
  end
end

UI.start_timer(2, false) { SU2MCLaunchSmoke.run }
