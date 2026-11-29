import { useEffect, useMemo, useState } from 'react';
import { api, errorMessage } from '../api/client';
import { Icon } from '../lib/icons';

interface Employee {
  loginName: string;
  realName: string;
}

/** 只能从公司员工目录里搜索选择，不允许手填工号；已保存的历史名单仍以 chip 形式保留，可单独移除。 */
export function EmployeePicker({
  value,
  onChange,
  disabled = false,
}: {
  value: string[];
  onChange: (next: string[]) => void;
  disabled?: boolean;
}) {
  const [keyword, setKeyword] = useState('');
  const [results, setResults] = useState<Employee[]>([]);
  const [searching, setSearching] = useState(false);
  const [error, setError] = useState('');
  const selected = useMemo(() => new Set(value), [value]);

  useEffect(() => {
    const q = keyword.trim();
    if (!q) {
      setResults([]);
      setError('');
      setSearching(false);
      return;
    }
    setSearching(true);
    const timer = setTimeout(async () => {
      try {
        const list = await api.employeeSearch(q);
        setResults(list.filter((e) => !selected.has(e.loginName)));
        setError(list.length ? '' : '没有找到匹配的员工，请确认姓名或工号。');
      } catch (e) {
        setResults([]);
        setError(errorMessage(e));
      } finally {
        setSearching(false);
      }
    }, 300);
    return () => clearTimeout(timer);
  }, [keyword, selected]);

  const add = (e: Employee) => {
    if (selected.has(e.loginName)) return;
    onChange([...value, e.loginName]);
    setKeyword('');
    setResults([]);
  };

  return (
    <div className={`emp-picker${disabled ? ' is-disabled' : ''}`}>
      {value.length ? (
        <div className="emp-chips">
          {value.map((login) => (
            <span className="emp-chip" key={login}>
              <code>{login}</code>
              <button type="button" aria-label={`移除 ${login}`} disabled={disabled} onClick={() => onChange(value.filter((x) => x !== login))}>
                <Icon name="close" />
              </button>
            </span>
          ))}
        </div>
      ) : null}
      <input
        className="field emp-search"
        value={keyword}
        disabled={disabled}
        spellCheck={false}
        placeholder="输入姓名或工号搜索公司员工"
        aria-label="搜索公司员工"
        onChange={(e) => setKeyword(e.target.value)}
      />
      {searching ? <p className="muted-note">正在搜索…</p> : null}
      {!searching && error ? <p className="muted-note">{error}</p> : null}
      {results.length ? (
        <ul className="emp-results">
          {results.map((e) => (
            <li key={e.loginName}>
              <button type="button" disabled={disabled} onClick={() => add(e)}>
                <span>
                  <b>{e.realName || e.loginName}</b>
                  <code>{e.loginName}</code>
                </span>
                <Icon name="plus" />
              </button>
            </li>
          ))}
        </ul>
      ) : null}
    </div>
  );
}
