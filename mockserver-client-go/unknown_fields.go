package mockserver

import (
	"bytes"
	"encoding/json"
	"reflect"
	"strings"
	"sync"
	"unicode/utf8"
)

// unknownFields holds the members of a decoded JSON object that its model has
// no field for -- a typo such as "httpRequst", or a field a newer MockServer
// added -- as raw JSON text ("a":1,"b":[2]) in the order they were read.
// MarshalJSON writes them back after the known fields, so MockServer sees the
// field and can name it. A string keeps the model comparable with ==, keeps
// every number's exact text, and cannot be filled by a caller.
type unknownFields string

// unknownHolder is a model that keeps its unknown members.
type unknownHolder interface {
	unknownMembers() *unknownFields
}

// marshalWithUnknown marshals typed, a copy of a model converted to a type
// without JSON methods, and adds the unknown members. With none it returns
// exactly what encoding/json produces for typed.
func marshalWithUnknown(typed interface{}, unknown unknownFields) ([]byte, error) {
	out, err := json.Marshal(typed)
	if err != nil || unknown == "" {
		return out, err
	}
	return unknown.appendTo(out), nil
}

// appendTo adds u's members to the end of object, the JSON object the known
// fields marshalled to. A member whose name object already has is left out, so
// no key is sent twice and the known field wins.
func (u unknownFields) appendTo(object []byte) []byte {
	if u == "" || len(object) < 2 || object[len(object)-1] != '}' {
		return object
	}
	written := map[string]bool{}
	forEachMember(object, func(key, _ []byte) { written[keyName(key)] = true })
	out := make([]byte, 0, len(object)+len(u)+1)
	out = append(out, object[:len(object)-1]...)
	first := len(written) == 0
	forEachMember([]byte("{"+string(u)+"}"), func(key, value []byte) {
		if wasWritten(written, keyName(key)) {
			return
		}
		if !first {
			out = append(out, ',')
		}
		first = false
		out = append(out, key...)
		out = append(out, ':')
		out = append(out, value...)
	})
	return append(out, '}')
}

// drop removes the members with one of names, matched as encoding/json
// matches a field name: ignoring case.
func (u *unknownFields) drop(names []string) {
	if *u == "" || len(names) == 0 {
		return
	}
	var buf bytes.Buffer
	forEachMember([]byte("{"+string(*u)+"}"), func(key, value []byte) {
		for _, name := range names {
			if strings.EqualFold(name, keyName(key)) {
				return
			}
		}
		if buf.Len() > 0 {
			buf.WriteByte(',')
		}
		buf.Write(key)
		buf.WriteByte(':')
		buf.Write(value)
	})
	*u = unknownFields(buf.String())
}

// wasWritten reports whether name, or a name encoding/json would read into
// the same field, is already in the object. Only a member kept in a form its
// field cannot hold (see modelField.rawForm) can differ from its field's name.
func wasWritten(written map[string]bool, name string) bool {
	if written[name] {
		return true
	}
	for key := range written {
		if strings.EqualFold(key, name) {
			return true
		}
	}
	return false
}

// keepUnknownTree stores the members of data no field took in root, a model
// data has just decoded into, and in the models nested in it, down to the next
// model with its own UnmarshalJSON. Walking after the decode, rather than giving
// every model an UnmarshalJSON, leaves the decode as it was: older encoding/json
// versions stop decoding a parent when a nested UnmarshalJSON fails.
func keepUnknownTree(data []byte, root unknownHolder) {
	walkModel(data, reflect.ValueOf(root).Elem())
}

func walkModel(data []byte, model reflect.Value) {
	holder, ok := model.Addr().Interface().(unknownHolder)
	if !ok {
		return
	}
	info := modelInfoOf(model.Type())
	holder.unknownMembers().keep(data, info, func(field *modelField, value []byte) {
		if field.descend {
			walkValue(value, model.FieldByIndex(field.index))
		}
	})
}

func walkValue(data []byte, v reflect.Value) {
	switch v.Kind() {
	case reflect.Ptr:
		if !v.IsNil() {
			walkValue(data, v.Elem())
		}
	case reflect.Slice, reflect.Array:
		forEachElement(data, func(i int, element []byte) {
			if i < v.Len() {
				walkValue(element, v.Index(i))
			}
		})
	case reflect.Struct:
		walkModel(data, v)
	}
}

// keep replaces u with the members of the JSON object data that info has no
// field for, or that are in a form their field cannot hold, and calls known
// with each other member. A JSON null leaves u alone, as it leaves every field
// alone.
func (u *unknownFields) keep(data []byte, info *modelInfo, known func(field *modelField, value []byte)) {
	i := skipSpace(data, 0)
	if i >= len(data) || data[i] != '{' {
		return
	}
	var members []keptMember
	forEachMember(data, func(key, value []byte) {
		field := info.field(key)
		if field != nil && field.rawForm != nil {
			for m := range members {
				if members[m].field == field {
					members[m].superseded = true // encoding/json keeps the last member for a field
				}
			}
			if field.rawForm(value) {
				members = append(members, keptMember{key: key, value: value, field: field})
				return
			}
		}
		if field != nil {
			if known != nil {
				known(field, value)
			}
			return
		}
		members = append(members, keptMember{key: key, value: value})
	})
	if len(members) == 0 {
		*u = ""
		return
	}
	var buf bytes.Buffer
	for n, member := range members {
		if member.superseded {
			continue
		}
		if member.field == nil && laterDuplicate(members[n+1:], member.key) {
			continue // encoding/json keeps the last of two equal keys, so this does too
		}
		if buf.Len() > 0 {
			buf.WriteByte(',')
		}
		buf.Write(member.key)
		buf.WriteByte(':')
		if json.Compact(&buf, member.value) != nil {
			buf.Write(member.value)
		}
	}
	*u = unknownFields(buf.String())
}

type keptMember struct {
	key, value []byte
	// field is set for a member kept because its field cannot hold it, and
	// superseded once a later member sets the same field
	field      *modelField
	superseded bool
}

func laterDuplicate(later []keptMember, key []byte) bool {
	name := keyName(key)
	for _, member := range later {
		if member.field == nil && keyName(member.key) == name {
			return true
		}
	}
	return false
}

// modelInfo lists the JSON member names encoding/json decodes into a struct
// type's fields.
type modelInfo struct {
	fields []modelField
	exact  map[string]*modelField
}

type modelField struct {
	name  string
	index []int
	// descend is set when the field holds models that do not decode themselves
	descend bool
	// rawForm, when set, reports a value the field's Go type cannot hold, such
	// as an object for a string field; the member is then kept as read
	rawForm func(value []byte) bool
}

// rawForms lists, per model type, the fields whose JSON can take a form the
// Go field cannot hold. The model's UnmarshalJSON must leave such a value
// undecoded rather than fail.
var rawForms = map[reflect.Type]map[string]func(value []byte) bool{}

var modelInfoCache sync.Map // reflect.Type -> *modelInfo

var (
	unmarshalerType   = reflect.TypeOf((*json.Unmarshaler)(nil)).Elem()
	unknownHolderType = reflect.TypeOf((*unknownHolder)(nil)).Elem()
)

func modelInfoOf(t reflect.Type) *modelInfo {
	if cached, ok := modelInfoCache.Load(t); ok {
		return cached.(*modelInfo)
	}
	info := &modelInfo{}
	addFields(info, t, nil)
	if forms := rawForms[t]; forms != nil {
		for i := range info.fields {
			info.fields[i].rawForm = forms[info.fields[i].name]
		}
	}
	info.exact = make(map[string]*modelField, len(info.fields))
	for i := range info.fields {
		if info.exact[info.fields[i].name] == nil {
			info.exact[info.fields[i].name] = &info.fields[i]
		}
	}
	cached, _ := modelInfoCache.LoadOrStore(t, info)
	return cached.(*modelInfo)
}

// addFields follows encoding/json's rules: a `json:"-"` field and an
// unexported field are skipped, and an untagged embedded struct's fields are
// promoted.
func addFields(info *modelInfo, t reflect.Type, parent []int) {
	for i := 0; i < t.NumField(); i++ {
		field := t.Field(i)
		index := append(append([]int{}, parent...), i)
		tag := field.Tag.Get("json")
		if tag == "-" {
			continue
		}
		name := tag
		if comma := strings.IndexByte(tag, ','); comma >= 0 {
			name = tag[:comma]
		}
		if field.Anonymous && name == "" && field.Type.Kind() == reflect.Struct {
			addFields(info, field.Type, index)
			continue
		}
		if !field.IsExported() {
			continue
		}
		if name == "" {
			name = field.Name
		}
		info.fields = append(info.fields, modelField{name: name, index: index, descend: holdsWalkedModels(field.Type)})
	}
}

// holdsWalkedModels reports whether values of t contain models that keep their
// unknown members but have no UnmarshalJSON of their own.
func holdsWalkedModels(t reflect.Type) bool {
	for t.Kind() == reflect.Ptr || t.Kind() == reflect.Slice || t.Kind() == reflect.Array {
		t = t.Elem()
	}
	pointer := reflect.PointerTo(t)
	return t.Kind() == reflect.Struct && pointer.Implements(unknownHolderType) && !pointer.Implements(unmarshalerType)
}

// field returns the field encoding/json decodes the member named by the raw
// JSON string key into: an exact match first, then a case-insensitive one.
func (info *modelInfo) field(key []byte) *modelField {
	if len(key) < 2 {
		return nil
	}
	if inner := key[1 : len(key)-1]; bytes.IndexByte(inner, '\\') < 0 {
		if field := info.exact[string(inner)]; field != nil {
			return field
		}
	}
	name := keyName(key)
	if field := info.exact[name]; field != nil {
		return field
	}
	for i := range info.fields {
		if strings.EqualFold(info.fields[i].name, name) {
			return &info.fields[i]
		}
	}
	return nil
}

// keyName unquotes a raw JSON string.
func keyName(raw []byte) string {
	if len(raw) < 2 {
		return ""
	}
	inner := raw[1 : len(raw)-1]
	if bytes.IndexByte(inner, '\\') < 0 && utf8.Valid(inner) {
		return string(inner)
	}
	var name string
	if json.Unmarshal(raw, &name) != nil {
		return string(inner)
	}
	return name
}

// forEachMember calls fn with the raw key and value of each member of the JSON
// object data, in order. data must be valid JSON, as it is once encoding/json
// has decoded or produced it.
func forEachMember(data []byte, fn func(key, value []byte)) {
	i := skipSpace(data, 0)
	if i >= len(data) || data[i] != '{' {
		return
	}
	i++
	for {
		i = skipSpace(data, i)
		if i >= len(data) || data[i] != '"' {
			return
		}
		keyEnd := skipString(data, i)
		key := data[i:keyEnd]
		i = skipSpace(data, keyEnd)
		if i >= len(data) || data[i] != ':' {
			return
		}
		i = skipSpace(data, i+1)
		valueEnd := skipValue(data, i)
		fn(key, data[i:valueEnd])
		i = skipSpace(data, valueEnd)
		if i >= len(data) || data[i] != ',' {
			return
		}
		i++
	}
}

// forEachElement calls fn with the index and raw value of each element of the
// JSON array data.
func forEachElement(data []byte, fn func(i int, element []byte)) {
	i := skipSpace(data, 0)
	if i >= len(data) || data[i] != '[' {
		return
	}
	i++
	for n := 0; ; n++ {
		i = skipSpace(data, i)
		if i >= len(data) || data[i] == ']' {
			return
		}
		end := skipValue(data, i)
		fn(n, data[i:end])
		i = skipSpace(data, end)
		if i >= len(data) || data[i] != ',' {
			return
		}
		i++
	}
}

func skipSpace(data []byte, i int) int {
	for i < len(data) && (data[i] == ' ' || data[i] == '\t' || data[i] == '\n' || data[i] == '\r') {
		i++
	}
	return i
}

// skipString returns the index after the string starting at data[i].
func skipString(data []byte, i int) int {
	for i++; i < len(data); i++ {
		switch data[i] {
		case '\\':
			i++
		case '"':
			return i + 1
		}
	}
	return len(data)
}

// skipValue returns the index after the value starting at data[i].
func skipValue(data []byte, i int) int {
	if i >= len(data) {
		return i
	}
	switch data[i] {
	case '"':
		return skipString(data, i)
	case '{', '[':
		depth := 0
		for i < len(data) {
			switch data[i] {
			case '"':
				i = skipString(data, i)
				continue
			case '{', '[':
				depth++
			case '}', ']':
				depth--
				if depth == 0 {
					return i + 1
				}
			}
			i++
		}
		return i
	}
	for i < len(data) {
		switch data[i] {
		case ',', '}', ']', ' ', '\t', '\n', '\r':
			return i
		}
		i++
	}
	return i
}
