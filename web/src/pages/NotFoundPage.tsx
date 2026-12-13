import { Link } from 'react-router-dom';
import { useDocumentTitle } from '../lib/hooks';

export default function NotFoundPage() {
  useDocumentTitle('Not found');

  return (
    <div className="notfound">
      <div className="notfound__code">404</div>
      <p className="notfound__text">That route is not part of the console.</p>
      <Link to="/runs" className="notfound__link">
        ← back to runs
      </Link>
    </div>
  );
}
