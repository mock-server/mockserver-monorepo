"""Keep the keys a model's ``from_dict`` did not read, and send them back from ``to_dict``.

The server, not the client, decides whether a field is allowed, so a key the model does not
know (a typo such as ``"paht"``, or a field added in a newer server) must reach the server as
written. ``preserve_unknown_fields`` wraps every model class in a module: ``from_dict`` runs
against a dict that records each key it touches, and ``to_dict`` adds back the untouched keys
without replacing any key the model itself writes.
"""

from __future__ import annotations

import copy
import functools
from typing import Any, Callable

_UNKNOWN_FIELDS_ATTRIBUTE = "_mockserver_unknown_fields"
_WRAPPED_MARKER = "_mockserver_keeps_unknown_fields"


class _ReadTrackingDict(dict):
    """A copy of the caller's dict that notes which keys were read.

    Anything that hands out the keys or the whole dict (iteration, ``items()``, ``copy()``,
    ``repr``, comparison, pickling, ``json.dumps``) counts as reading every key, so an unknown
    field is recorded only when no code could have seen it.
    """

    __slots__ = ("_read", "_all_read")

    def __init__(self, data: dict) -> None:
        super().__init__(data)
        self._read: set = set()
        self._all_read = False

    def _saw(self, key: Any) -> None:
        try:
            self._read.add(key)
        except TypeError:
            self._all_read = True

    def _saw_all(self) -> None:
        self._all_read = True

    def unread(self) -> dict:
        if self._all_read:
            return {}
        return {key: dict.__getitem__(self, key) for key in dict.keys(self) if key not in self._read}

    def __getitem__(self, key):
        self._saw(key)
        return super().__getitem__(key)

    def get(self, key, default=None):
        self._saw(key)
        return super().get(key, default)

    def __contains__(self, key):
        self._saw(key)
        return super().__contains__(key)

    def pop(self, key, *default):
        self._saw(key)
        return super().pop(key, *default)

    def setdefault(self, key, default=None):
        self._saw(key)
        return super().setdefault(key, default)

    def __setitem__(self, key, value):
        self._saw(key)
        super().__setitem__(key, value)

    def __delitem__(self, key):
        self._saw(key)
        super().__delitem__(key)


def _reads_every_key(name: str) -> Callable:
    method = getattr(dict, name)

    @functools.wraps(method)
    def wrapper(self, *args, **kwargs):
        self._saw_all()
        return method(self, *args, **kwargs)

    return wrapper


for _name in (
    "__iter__", "__reversed__", "keys", "items", "values", "copy", "popitem", "clear", "update",
    "__repr__", "__eq__", "__ne__", "__or__", "__ror__", "__ior__", "__reduce__", "__reduce_ex__",
):
    setattr(_ReadTrackingDict, _name, _reads_every_key(_name))
_ReadTrackingDict.__hash__ = None  # type: ignore[assignment]
_ReadTrackingDict.__str__ = _ReadTrackingDict.__repr__  # type: ignore[assignment]


def _tracking_copy(self: _ReadTrackingDict) -> dict:
    self._saw_all()
    return dict.copy(self)


def _tracking_deepcopy(self: _ReadTrackingDict, memo: dict) -> dict:
    self._saw_all()
    return copy.deepcopy(dict(dict.items(self)), memo)


_ReadTrackingDict.__copy__ = _tracking_copy  # type: ignore[attr-defined]
_ReadTrackingDict.__deepcopy__ = _tracking_deepcopy  # type: ignore[attr-defined]


def unknown_fields(model: Any) -> dict:
    """The fields ``from_dict`` kept because the model has no attribute for them."""
    return dict(getattr(model, _UNKNOWN_FIELDS_ATTRIBUTE, None) or {})


def copy_unknown_fields(source: Any, target: Any) -> Any:
    fields = getattr(source, _UNKNOWN_FIELDS_ATTRIBUTE, None)
    if fields:
        object.__setattr__(target, _UNKNOWN_FIELDS_ATTRIBUTE, dict(fields))
    return target


def _keeps_unknown_fields(result: Any) -> bool:
    return getattr(type(result), _WRAPPED_MARKER, False)


def tracking_reads(read: Callable) -> Callable:
    """Wrap a function that builds a model from a dict so the model keeps the unread keys."""

    @functools.wraps(read)
    def wrapper(*args, **kwargs):
        data = kwargs["data"] if "data" in kwargs else (args[-1] if args else None)
        if not isinstance(data, dict) or isinstance(data, _ReadTrackingDict):
            # None, a list or a string, or a dict an outer reader is already tracking: that
            # outer reader records what is left unread on the model it returns.
            return read(*args, **kwargs)
        tracker = _ReadTrackingDict(data)
        if "data" in kwargs:
            result = read(*args, **{**kwargs, "data": tracker})
        else:
            result = read(*args[:-1], tracker, **kwargs)
        if result is tracker:
            return data
        if _keeps_unknown_fields(result):
            unread = tracker.unread()
            if unread:
                object.__setattr__(result, _UNKNOWN_FIELDS_ATTRIBUTE, unread)
        return result

    return wrapper


def _writing_unknown_fields(write: Callable) -> Callable:
    @functools.wraps(write)
    def wrapper(self, *args, **kwargs):
        result = write(self, *args, **kwargs)
        fields = getattr(self, _UNKNOWN_FIELDS_ATTRIBUTE, None)
        if fields and isinstance(result, dict):
            result = dict(result)
            for key, value in fields.items():
                if key not in result:
                    result[key] = value
        return result

    return wrapper


def preserve_unknown_fields(namespace: dict) -> None:
    """Make every model class defined in ``namespace`` keep and send back unknown fields."""
    for value in list(namespace.values()):
        if not isinstance(value, type) or value.__module__ != namespace.get("__name__"):
            continue
        if getattr(value, _WRAPPED_MARKER, False):
            continue
        own = value.__dict__
        if "to_dict" not in own:
            continue
        setattr(value, "to_dict", _writing_unknown_fields(own["to_dict"]))
        from_dict = own.get("from_dict")
        if isinstance(from_dict, classmethod):
            setattr(value, "from_dict", classmethod(tracking_reads(from_dict.__func__)))
        elif isinstance(from_dict, staticmethod):
            setattr(value, "from_dict", staticmethod(tracking_reads(from_dict.__func__)))
        setattr(value, _WRAPPED_MARKER, True)
