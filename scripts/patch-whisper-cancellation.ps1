param([Parameter(Mandatory=$true)][string]$SourceDirectory)
$ErrorActionPreference='Stop'
$file=Join-Path $SourceDirectory 'src/whisper.cpp'
$originalHash='02566a39137a14e0798ec0d88e78bd626f21e7549bc27d1cb5e4a30b101a0f7e'
$source=[IO.File]::ReadAllText($file)
$marker='// Ripple: scope cancellation across automatic language detection and scheduled CPU graphs.'
if($source.Contains($marker)){
    if((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant() -ne '714911f512fa6acb36920130d082ffd7cfe817bec153a7155140633aeec80928'){throw 'Modified Whisper cancellation patch'}
    return
}
if((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant() -ne $originalHash){throw 'Unexpected Whisper source; cannot apply cancellation patch'}
function Replace-Once([string]$before,[string]$after){
    if($script:source.Split([string[]]@($before),[StringSplitOptions]::None).Length -ne 2){throw 'Whisper cancellation patch anchor mismatch'}
    $script:source=$script:source.Replace($before,$after)
}
$scope=@'
// Ripple: scope cancellation across automatic language detection and scheduled CPU graphs.
static thread_local ggml_abort_callback ripple_abort_callback = nullptr;
static thread_local void * ripple_abort_data = nullptr;
struct ripple_abort_scope {
    ggml_abort_callback previous;
    void * previous_data;
    ripple_abort_scope(ggml_abort_callback callback, void * data)
        : previous(ripple_abort_callback), previous_data(ripple_abort_data) {
        ripple_abort_callback = callback; ripple_abort_data = data;
    }
    ~ripple_abort_scope() {
        ripple_abort_callback = previous; ripple_abort_data = previous_data;
    }
};

'@
Replace-Once "// ggml helpers`n//`n" "// ggml helpers`n//`n`n$scope"
Replace-Once '        auto * fn_set_n_threads = (ggml_backend_set_n_threads_t) ggml_backend_reg_get_proc_address(reg, "ggml_backend_set_n_threads");' @'
        auto * fn_set_abort = (ggml_backend_set_abort_callback_t) ggml_backend_reg_get_proc_address(reg, "ggml_backend_set_abort_callback");
        if (fn_set_abort) fn_set_abort(backend, ripple_abort_callback, ripple_abort_data);
        auto * fn_set_n_threads = (ggml_backend_set_n_threads_t) ggml_backend_reg_get_proc_address(reg, "ggml_backend_set_n_threads");
'@
Replace-Once "    // clear old results`n    auto & result_all = state->result_all;" "    ripple_abort_scope abort_scope(params.abort_callback, params.abort_callback_user_data);`n    if (params.abort_callback && params.abort_callback(params.abort_callback_user_data)) return -9;`n    // clear old results`n    auto & result_all = state->result_all;"
[IO.File]::WriteAllText($file,$source,[Text.UTF8Encoding]::new($false))
