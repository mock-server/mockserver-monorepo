(function () {
    var input = document.getElementById('configPropertyFilter');
    var rows = document.querySelectorAll('#configPropertyIndex tbody tr');
    if (!input) { return; }
    input.addEventListener('input', function () {
        var q = this.value.toLowerCase();
        rows.forEach(function (row) {
            row.style.display = (!q || row.textContent.toLowerCase().indexOf(q) !== -1) ? '' : 'none';
        });
    });
}());
