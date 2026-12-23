/*
 * mockserver
 * http://mock-server.com
 *
 * Copyright (c) 2014 James Bloom
 * Licensed under the Apache License, Version 2.0
 */

'use strict';

module.exports = function (grunt) {

    grunt.initConfig({
        exec: {
            stop_existing_mockservers: '../scripts/stop_MockServer.sh',
            typecheck: 'npm run typecheck',
            node_test: 'node test/run_node_tests.js test/no_proxy/mcp_mock_builder_test.js test/no_proxy/mock_server_node_client_test.js test/with_proxy/proxy_client_node_test.js',
            node_test_local: 'node test/run_with_local_server.js',
            lint: 'npm run lint'
        },
        start_mockserver: {
            options: {
                serverPort: parseInt(process.env.MOCKSERVER_PORT, 10) || 1080,
                jvmOptions: [
                    '-Dmockserver.enableCORSForAllResponses=true',
                    '-Dmockserver.corsAllowMethods="CONNECT, DELETE, GET, HEAD, OPTIONS, POST, PUT, PATCH, TRACE"',
                    '-Dmockserver.corsAllowHeaders="Allow, Content-Encoding, Content-Length, Content-Type, ETag, Expires, Last-Modified, Location, Server, Vary, Authorization"',
                    '-Dmockserver.corsAllowCredentials=true -Dmockserver.corsMaxAgeInSeconds=300'
                ],
                mockServerVersion: process.env.MOCKSERVER_VERSION || require('./package.json').version,
                verbose: false
            }
        },
        stop_mockserver: {
            options: {
                serverPort: parseInt(process.env.MOCKSERVER_PORT, 10) || 1080
            }
        },
    });

    grunt.loadNpmTasks('grunt-exec');
    grunt.loadNpmTasks('mockserver-node');
    grunt.registerTask('ts', ['exec:typecheck']);
    // Default: test against the MockServer jar built from this checkout (current code).
    grunt.registerTask('test_node', ['ts', 'exec:node_test_local']);
    grunt.registerTask('test_node_external', ['exec:node_test']);
    grunt.registerTask('test', ['exec:node_test_local']);
    // Legacy: test against the published `mockserver-node` download (a fixed MockServer release).
    grunt.registerTask('test_node_download', ['ts', 'start_mockserver', 'exec:node_test', 'stop_mockserver']);

    grunt.registerTask('default', ['exec:stop_existing_mockservers', 'exec:lint', 'test_node']);
    grunt.registerTask('headless', ['exec:stop_existing_mockservers', 'exec:lint', 'test_node']);
};
