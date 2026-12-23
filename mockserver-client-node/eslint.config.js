'use strict';

// Translated from the former .jshintrc: the first rules map its options, the
// rest jshint's common default warnings. Rarer defaults with no core rule:
// W001, W005, W006/W007, W034, W040, W056, W067, W068, W083 (outer variable), W103
// (literal __proto__ key), W113, W120, W139, W143, W148, HTML-like comments.
// `semi`, `wrap-iife`, `new-parens`, `no-extra-semi`, `comma-style` and
// `no-floating-decimal` are deprecated core rules.

// jshint's `node: true` set (its typed arrays come with ecmaVersion). Not
// `globals.node`, which also admits fetch, structuredClone, AbortController
// and other globals that the engines floor (Node 14.17) lacks.
const jshintNodeGlobals = {
    __filename: 'readonly',
    __dirname: 'readonly',
    GLOBAL: 'readonly',
    global: 'readonly',
    module: 'readonly',
    require: 'readonly',
    Intl: 'readonly',
    Buffer: 'writable',
    console: 'writable',
    exports: 'writable',
    process: 'writable',
    setTimeout: 'writable',
    clearTimeout: 'writable',
    setInterval: 'writable',
    clearInterval: 'writable',
    setImmediate: 'writable',
    clearImmediate: 'writable',
    URL: 'writable',
    URLSearchParams: 'writable'
};

// The files the jshint task covered; everything else is ignored.
const linted = [
    '*.js',
    'test/**/*.js',
    'examples/**/*.js'
];

module.exports = [
    {
        ignores: ['**/*.{js,cjs,mjs}'].concat(linted.map(function (pattern) {
            return '!' + pattern;
        }), [
            // Playwright specs, covered by `npm run test:browser` and tsc.
            'test/browser/**'
        ])
    },
    {
        files: linted,
        languageOptions: {
            ecmaVersion: 2020, // esversion: 11
            sourceType: 'commonjs',
            globals: Object.assign({}, jshintNodeGlobals, { // node
                window: 'writable',
                WebSocket: 'writable',
                XMLHttpRequest: 'writable',
                HttpRequest: 'writable',
                jasmine: 'writable',
                expect: 'writable',
                describe: 'writable',
                beforeEach: 'writable',
                afterEach: 'writable',
                it: 'writable',
                navigator: 'writable',
                unescape: 'writable'
            })
        },
        linterOptions: {
            reportUnusedDisableDirectives: 'error'
        },
        rules: {
            'curly': 'error', // curly
            'eqeqeq': ['error', 'always', {null: 'ignore'}], // eqeqeq + eqnull
            'wrap-iife': ['error', 'any'], // immed
            'no-use-before-define': 'error', // latedef
            'new-cap': ['error', {properties: false}], // newcap: bare names only
            'no-caller': 'error', // noarg
            'no-undef': 'error', // undef
            // jshint default warnings (laxbreak: no operator-linebreak)
            'semi': 'error',
            'no-unused-expressions': 'error',
            'no-redeclare': 'error',
            'no-dupe-keys': 'error',
            'no-dupe-args': 'error',
            'no-duplicate-case': 'error',
            'use-isnan': 'error',
            'valid-typeof': 'error',
            'no-eval': 'error',
            'no-implied-eval': 'error',
            'no-new-func': 'error',
            'no-new-wrappers': 'error',
            'no-array-constructor': 'error',
            'no-loop-func': 'error',
            'no-fallthrough': 'error',
            'no-global-assign': 'error',
            'no-shadow-restricted-names': 'error',
            'no-unreachable': 'error',
            'no-delete-var': 'error',
            'no-debugger': 'error',
            'new-parens': 'error',
            'no-sparse-arrays': 'error',
            'no-with': 'error',
            'no-octal': 'error',
            'no-func-assign': 'error',
            'no-ex-assign': 'error',
            'no-const-assign': 'error',
            'no-multi-str': 'error',
            'no-object-constructor': 'error',
            'no-unsafe-negation': 'error',
            'no-extra-semi': 'error',
            'block-scoped-var': 'error',
            'no-undef-init': 'error',
            'no-inner-declarations': ['error', 'functions', {blockScopedFunctions: 'disallow'}],
            'no-proto': 'error',
            'no-iterator': 'error',
            'require-yield': 'error',
            'accessor-pairs': 'error',
            'no-floating-decimal': 'error',
            'no-dupe-class-members': 'error',
            'no-empty-pattern': 'error',
            'default-param-last': 'error',
            'no-obj-calls': 'error',
            'no-loss-of-precision': 'error',
            'no-new-native-nonconstructor': 'error',
            'no-labels': ['error', {allowLoop: true, allowSwitch: true}],
            'comma-style': ['error', 'last'],
            'no-script-url': 'error'
        }
    }
];
